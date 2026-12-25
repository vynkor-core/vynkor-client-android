//! The `Agent` object — Kotlin's handle on the Rust core.
//!
//! Owns a dedicated tokio runtime on a background thread, one reconnect loop
//! for the single device connection (`DeviceConn` to the host) multiplexing all
//! capabilities, the capability-provider slots, and the Kotlin→Rust push paths.
//! No Android APIs here — Kotlin implements the foreign traits (ffi.rs), Rust
//! runs the protocol.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{RecvTimeoutError, Sender as StdSender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread::JoinHandle;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use prost::Message;
use tokio::sync::{mpsc, watch};
use vynkor_wire::framing::FLAG_RAW_BINARY;
use vynkor_wire::proto::vynkor::{
    envelope, ActionRequest, ActionStatus, CommandStatus, Envelope, KernelCommand, SessionClose,
};

use crate::caps;
use crate::error::AgentError;
use crate::ffi::{
    ActionReply, ActionReplyStatus, AgentConfig, AgentObserver, BatteryProvider, BluetoothProvider,
    BrightnessProvider, CalendarProvider, CallsProvider, ClipboardProvider, ConnectionStatus,
    ContactsProvider, DeviceInfoProvider, DndProvider, FlashlightProvider, LauncherProvider,
    Location, LocationProvider, RingerProvider, SmsProvider, SpeakerSink, StreamListener,
    WifiProvider,
};
use crate::protocol::{build_frame, check_payload_size, is_kernel_routed, target_str, Frame};
use crate::transport::{DeviceConn, RegisterParams, BACKOFF_INITIAL, BACKOFF_MAX};
use rtrb::{Consumer, Producer, RingBuffer};

/// Capability that carries outbound request/response traffic (target "kernel",
/// routed by action name). It has no host→device actions of its own.
pub const CHAT_CAP: &str = "chat";

/// One streaming request the core is routing frames for (CD-03).
struct StreamEntry {
    listener: Arc<dyn StreamListener>,
    accepted: bool,
    /// Stop pressed before the provider accepted: the kernel refuses a
    /// close for an unaccepted session, so the close goes out on acceptance.
    cancelled: bool,
}

/// Extra headroom over a request's timeout so the kernel's own terminal
/// `ACTION_TIMEOUT` response can arrive instead of the device racing it.
const REQUEST_TIMEOUT_MARGIN: Duration = Duration::from_secs(5);

/// Device→host liveness ping cadence; a host that sends nothing for two
/// intervals is treated as dead (half-open TCP detection).
const PING_INTERVAL: Duration = Duration::from_secs(20);

/// Read deadline: no inbound frame for this long ⇒ tear the connection down
/// and reconnect, instead of hanging on a silently-lost TCP peer forever.
const READ_DEADLINE: Duration = Duration::from_secs(40);

/// A capability session that survived at least this long was healthy; its end
/// resets the reconnect backoff instead of leaving it parked at the maximum.
const BACKOFF_RESET_AFTER: Duration = Duration::from_secs(60);

/// stop() waits at most this long for in-flight provider calls (blocking
/// JVM upcalls) before the runtime is torn down; a wedged provider must not
/// hang the service's cleanup thread forever.
const RUNTIME_SHUTDOWN_GRACE: Duration = Duration::from_secs(2);

/// Lifecycle state; `is_connected()` is the only part visible to Kotlin.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AgentState {
    Stopped,
    Starting,
    Connected,
    Disconnected,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|p| {
        // №52: recovery from a poisoned lock is deliberate (a panicking
        // observer must not brick the agent), but data consistency under the
        // mutex is no longer guaranteed — say so in the log.
        tracing::warn!("poisoned lock recovered; guarded state may be inconsistent");
        p.into_inner()
    })
}

/// Frames the push paths queue onto a live connection; the per-cap write loop
/// drains the channel and MACs each frame with the session key.
#[derive(Debug)]
pub struct Outbound {
    pub frame: Frame,
}

/// Rust-owned agent: created by Kotlin, then capability providers (foreign
/// traits) are registered and the lifecycle is driven from Kotlin.
#[derive(uniffi::Object)]
pub struct Agent {
    config: AgentConfig,
    current_jwt: Mutex<String>,
    state: Mutex<AgentState>,
    shutdown: AtomicBool,
    stop_tx: Mutex<Option<watch::Sender<bool>>>,
    runtime: Mutex<Option<JoinHandle<()>>>,
    battery: Mutex<Option<Arc<dyn BatteryProvider>>>,
    location: Mutex<Option<Arc<dyn LocationProvider>>>,
    clipboard: Mutex<Option<Arc<dyn ClipboardProvider>>>,
    contacts: Mutex<Option<Arc<dyn ContactsProvider>>>,
    speaker: Mutex<Option<Arc<dyn SpeakerSink>>>,
    device_info: Mutex<Option<Arc<dyn DeviceInfoProvider>>>,
    wifi: Mutex<Option<Arc<dyn WifiProvider>>>,
    bluetooth: Mutex<Option<Arc<dyn BluetoothProvider>>>,
    dnd: Mutex<Option<Arc<dyn DndProvider>>>,
    ringer: Mutex<Option<Arc<dyn RingerProvider>>>,
    brightness: Mutex<Option<Arc<dyn BrightnessProvider>>>,
    flashlight: Mutex<Option<Arc<dyn FlashlightProvider>>>,
    launcher: Mutex<Option<Arc<dyn LauncherProvider>>>,
    sms: Mutex<Option<Arc<dyn SmsProvider>>>,
    calls: Mutex<Option<Arc<dyn CallsProvider>>>,
    calendar: Mutex<Option<Arc<dyn CalendarProvider>>>,
    /// live outbound channels per capability, for the push paths
    caps: Mutex<HashMap<String, mpsc::Sender<Outbound>>>,
    live: AtomicUsize,
    /// in-flight outbound requests, keyed by action_id; the inbound dispatch
    /// loop resolves these when the correlated ActionResponse arrives
    pending: Mutex<HashMap<String, StdSender<ActionReply>>>,
    /// CD-03: in-flight streaming requests, keyed by action_id
    streams: Mutex<HashMap<String, StreamEntry>>,
    action_seq: AtomicU64,
    /// outbound frames dropped because a per-cap queue was full or an
    /// oversized payload was rejected; logged and reset at session teardown
    dropped_outbound: AtomicU64,
    observer: Mutex<Option<Arc<dyn AgentObserver>>>,
    pub(crate) speaker_ring_prod: Arc<Mutex<Producer<u8>>>,
    pub(crate) speaker_ring_cons: Arc<Mutex<Consumer<u8>>>,
    pub(crate) speaker_eos: Arc<AtomicBool>,
    pub(crate) speaker_pending_bytes: Arc<AtomicUsize>,
    pub(crate) speaker_sample_rate: Arc<AtomicU32>,
    pub(crate) opus_decoders: Arc<Mutex<HashMap<u32, opus::Decoder>>>,
}

#[uniffi::export]
impl Agent {
    /// Reconnect with fresh credentials without interrupting live audio or chat.
    pub fn update_access_token(&self, token: String) {
        *lock(&self.current_jwt) = token;
    }

    #[uniffi::constructor]
    pub fn new(config: AgentConfig) -> Self {
        init_tracing();
        let (prod, cons) = RingBuffer::new(2_000_000);
        Self {
            current_jwt: Mutex::new(config.jwt_token.clone()),
            config,
            state: Mutex::new(AgentState::Stopped),
            shutdown: AtomicBool::new(false),
            stop_tx: Mutex::new(None),
            runtime: Mutex::new(None),
            battery: Mutex::new(None),
            location: Mutex::new(None),
            clipboard: Mutex::new(None),
            contacts: Mutex::new(None),
            speaker: Mutex::new(None),
            device_info: Mutex::new(None),
            wifi: Mutex::new(None),
            bluetooth: Mutex::new(None),
            dnd: Mutex::new(None),
            ringer: Mutex::new(None),
            brightness: Mutex::new(None),
            flashlight: Mutex::new(None),
            launcher: Mutex::new(None),
            sms: Mutex::new(None),
            calls: Mutex::new(None),
            calendar: Mutex::new(None),
            caps: Mutex::new(HashMap::new()),
            live: AtomicUsize::new(0),
            pending: Mutex::new(HashMap::new()),
            streams: Mutex::new(HashMap::new()),
            action_seq: AtomicU64::new(0),
            dropped_outbound: AtomicU64::new(0),
            observer: Mutex::new(None),
            speaker_ring_prod: Arc::new(Mutex::new(prod)),
            speaker_ring_cons: Arc::new(Mutex::new(cons)),
            speaker_eos: Arc::new(AtomicBool::new(false)),
            speaker_pending_bytes: Arc::new(AtomicUsize::new(0)),
            speaker_sample_rate: Arc::new(AtomicU32::new(24000)),
            opus_decoders: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    // ---- lifecycle ----

    /// Connect to the host: spawn the tokio runtime + one reconnect loop per
    /// capability on a background thread. Returns immediately.
    pub fn start(self: Arc<Self>) {
        if *lock(&self.state) != AgentState::Stopped {
            tracing::warn!("agent already running");
            return;
        }
        // R-07: stop() latches this flag; without resetting it a restarted
        // agent would exit every cap loop on its first iteration.
        self.shutdown.store(false, Ordering::SeqCst);
        // Register the stop channel BEFORE spawning: stop() right after
        // start() must always find a sender, or join() would hang forever.
        let (stop_tx, stop_rx) = watch::channel(false);
        *lock(&self.stop_tx) = Some(stop_tx);
        // Before spawning: the runtime may connect (-> Connected) before this
        // thread gets to run again, and must not be overwritten with Starting.
        *lock(&self.state) = AgentState::Starting;
        let me = Arc::clone(&self);
        let handle = std::thread::Builder::new()
            .name("vynkor-agent".into())
            .spawn(move || {
                let rt = tokio::runtime::Builder::new_multi_thread()
                    .enable_all()
                    .worker_threads(4) // R-08: headroom so one slow foreign call can't starve the rest
                    .thread_name("vynkor-agent-rt")
                    .build()
                    .expect("tokio runtime");
                rt.block_on(me.run(stop_rx));
                rt.shutdown_timeout(RUNTIME_SHUTDOWN_GRACE);
            })
            .expect("spawn agent thread");
        *lock(&self.runtime) = Some(handle);
        self.notify_status(ConnectionStatus::Connecting);
    }

    /// Gracefully stop all connections and the runtime thread.
    pub fn stop(&self) {
        self.shutdown.store(true, Ordering::SeqCst);
        if let Some(tx) = lock(&self.stop_tx).take() {
            let _ = tx.send(true);
        }
        if let Some(handle) = lock(&self.runtime).take() {
            let _ = handle.join();
        }
        // The session task was cancelled with the runtime, so its own
        // teardown (live counter, cap channels) never ran — do it here, or a
        // restarted agent reports is_connected() over dead channels.
        lock(&self.caps).clear();
        self.live.store(0, Ordering::Relaxed);
        lock(&self.opus_decoders).clear();
        self.purge_pending();
        self.purge_streams();
        *lock(&self.state) = AgentState::Stopped;
    }

    pub fn is_connected(&self) -> bool {
        self.live.load(Ordering::Relaxed) > 0
    }

    /// True once `start()` has been called (regardless of connection state).
    pub fn is_started(&self) -> bool {
        *lock(&self.state) != AgentState::Stopped
    }

    // ---- capability providers (Kotlin implements, Rust pulls) ----

    pub fn set_battery(&self, p: Arc<dyn BatteryProvider>) {
        *lock(&self.battery) = Some(p);
    }

    pub fn set_location(&self, p: Arc<dyn LocationProvider>) {
        *lock(&self.location) = Some(p);
    }

    pub fn set_clipboard(&self, p: Arc<dyn ClipboardProvider>) {
        *lock(&self.clipboard) = Some(p);
    }

    pub fn set_contacts(&self, p: Arc<dyn ContactsProvider>) {
        *lock(&self.contacts) = Some(p);
    }

    pub fn set_speaker(&self, p: Arc<dyn SpeakerSink>) {
        *lock(&self.speaker) = Some(p);
    }

    pub fn set_device_info(&self, p: Arc<dyn DeviceInfoProvider>) {
        *lock(&self.device_info) = Some(p);
    }

    pub fn set_wifi(&self, p: Arc<dyn WifiProvider>) {
        *lock(&self.wifi) = Some(p);
    }

    pub fn set_bluetooth(&self, p: Arc<dyn BluetoothProvider>) {
        *lock(&self.bluetooth) = Some(p);
    }

    pub fn set_dnd(&self, p: Arc<dyn DndProvider>) {
        *lock(&self.dnd) = Some(p);
    }

    pub fn set_ringer(&self, p: Arc<dyn RingerProvider>) {
        *lock(&self.ringer) = Some(p);
    }

    pub fn set_brightness(&self, p: Arc<dyn BrightnessProvider>) {
        *lock(&self.brightness) = Some(p);
    }

    pub fn set_flashlight(&self, p: Arc<dyn FlashlightProvider>) {
        *lock(&self.flashlight) = Some(p);
    }

    pub fn set_launcher(&self, p: Arc<dyn LauncherProvider>) {
        *lock(&self.launcher) = Some(p);
    }

    pub fn set_sms(&self, p: Arc<dyn SmsProvider>) {
        *lock(&self.sms) = Some(p);
    }

    pub fn set_calls(&self, p: Arc<dyn CallsProvider>) {
        *lock(&self.calls) = Some(p);
    }

    pub fn set_calendar(&self, p: Arc<dyn CalendarProvider>) {
        *lock(&self.calendar) = Some(p);
    }

    pub fn set_observer(&self, o: Arc<dyn AgentObserver>) {
        *lock(&self.observer) = Some(o);
    }

    /// Send an outbound `ActionRequest` to `target` ("kernel" for action-name
    /// routing, or a specific plugin id) and block until the correlated
    /// `ActionResponse` arrives or `timeout_ms` elapses. Call from a
    /// background thread — never the Android main thread (the reply can take
    /// tens of seconds).
    pub fn request(
        &self,
        target: String,
        action: String,
        params_json: Vec<u8>,
        timeout_ms: u32,
    ) -> ActionReply {
        let action_id = self.next_action_id();
        let req = ActionRequest {
            action_id: action_id.clone(),
            action,
            params_json,
            timeout_ms,
            streaming: false,
            caller_plugin_id: String::new(),
            target_plugin: String::new(),
        };
        let payload = envelope::Payload::ActionRequest(req);
        self.round_trip(&action_id, &target, payload, timeout_ms)
    }

    /// Run one of this phone's own abilities (`flashlight`, `sms`, …) for the
    /// chat on the phone itself: no host and no connection are needed. The
    /// verb is `params.action`, as in a host call. Blocks — an SMS or a call
    /// waits for the user's tap — so never call it from the main thread.
    pub fn run_local(&self, cap: String, params_json: Vec<u8>) -> ActionReply {
        let req = ActionRequest {
            action: format!("local.{cap}"),
            params_json,
            ..Default::default()
        };
        let env = caps::handle_action_request(self, &cap, req);
        let Some(envelope::Payload::ActionResponse(r)) = env.payload else {
            unreachable!("handle_action_request always answers with ActionResponse");
        };
        ActionReply {
            status: map_action_status(r.status),
            data_json: r.data_json,
            error: r.error,
        }
    }

    /// Run a read-only kernel command (`list_plugins`, `health_check`, …) and
    /// block for its ack. The host decides by this device's grants; without
    /// one the reply is `PermissionDenied`. Same threading rule as
    /// [`Agent::request`].
    pub fn kernel_command(&self, command: String, timeout_ms: u32) -> ActionReply {
        let command_id = self.next_action_id();
        let payload = envelope::Payload::KernelCommand(KernelCommand {
            command_id: command_id.clone(),
            command,
            params_json: Vec::new(),
        });
        self.round_trip(&command_id, "kernel", payload, timeout_ms)
    }

    /// CD-03: send an `ActionRequest{streaming: true}` and route its
    /// session frames to `listener` instead of blocking for one reply.
    /// Returns the action_id to pass to [`Agent::cancel_stream`]; when the
    /// request cannot even be sent the listener gets `on_failed` (Local)
    /// before this returns.
    pub fn request_stream(
        &self,
        target: String,
        action: String,
        params_json: Vec<u8>,
        timeout_ms: u32,
        listener: Arc<dyn StreamListener>,
    ) -> String {
        let action_id = self.next_action_id();
        lock(&self.streams).insert(
            action_id.clone(),
            StreamEntry {
                listener: Arc::clone(&listener),
                accepted: false,
                cancelled: false,
            },
        );
        let req = ActionRequest {
            action_id: action_id.clone(),
            action,
            params_json,
            timeout_ms,
            streaming: true,
            caller_plugin_id: String::new(),
            target_plugin: String::new(),
        };
        if let Err(error) = self.send_chat_envelope(&target, envelope::Payload::ActionRequest(req))
        {
            lock(&self.streams).remove(&action_id);
            notify_stream(&listener, |l| {
                l.on_failed(ActionReply {
                    status: ActionReplyStatus::Local,
                    data_json: Vec::new(),
                    error,
                })
            });
        }
        action_id
    }

    /// Stop a stream started by [`Agent::request_stream`]: an accepted one
    /// gets a `SessionClose` (the provider stops producing); an unaccepted
    /// one is closed as soon as it is accepted. The listener hears nothing
    /// more either way. Unknown ids are ignored.
    pub fn cancel_stream(&self, action_id: String) {
        let accepted = {
            let mut streams = lock(&self.streams);
            match streams.get_mut(&action_id) {
                None => return,
                Some(entry) if entry.accepted => {
                    streams.remove(&action_id);
                    true
                }
                Some(entry) => {
                    entry.cancelled = true;
                    false
                }
            }
        };
        if accepted {
            self.close_session(&action_id);
        }
    }

    // ---- Kotlin -> Rust push paths (event-driven capabilities) ----

    /// PCM from the mic (Kotlin `AudioRecord`, 16 kHz mono s16le). v1: PCM
    /// passthrough (`AUDIO_CODEC_PCM_S16LE`); Opus encode is a follow-up.
    pub fn push_mic_pcm(&self, pcm: Vec<u8>) {
        let Some(tx) = self.live_channel("mic") else {
            tracing::warn!("mic: no live connection, dropping {} bytes", pcm.len());
            return;
        };
        let chunk = vynkor_wire::proto::vynkor::AudioStreamChunk {
            stream_id: 0,
            codec: vynkor_wire::proto::vynkor::AudioCodec::PcmS16le as i32,
            sample_rate: 16_000,
            channels: 1,
            data: pcm,
            end_of_stream: false,
        };
        let env = Envelope {
            payload: Some(envelope::Payload::AudioStreamChunk(chunk)),
            ..Default::default()
        };
        self.send_raw_frame(&tx, env, "stt");
    }

    /// A notification arrived (Kotlin `NotificationListenerService`) — publish
    /// it as a device event on the host.
    pub fn on_notification(&self, app: String, title: String, body: String) {
        let Some(tx) = self.live_channel("notifications") else {
            tracing::warn!("notifications: no live connection, dropping");
            return;
        };
        let payload = serde_json::json!({ "app": app, "title": title, "body": body });
        let ev = vynkor_wire::proto::vynkor::EventPublish {
            event_type: "notification".into(),
            payload_json: serde_json::to_vec(&payload).unwrap_or_default(),
        };
        let env = Envelope {
            payload: Some(envelope::Payload::EventPublish(ev)),
            ..Default::default()
        };
        self.send_raw_frame(&tx, env, "kernel");
    }

    /// The clipboard changed on the device — publish as a device event.
    pub fn on_clipboard_change(&self, text: String) {
        let Some(tx) = self.live_channel("clipboard") else {
            tracing::warn!("clipboard: no live connection, dropping");
            return;
        };
        let payload = serde_json::json!({ "text": text });
        let ev = vynkor_wire::proto::vynkor::EventPublish {
            event_type: "clipboard_changed".into(),
            payload_json: serde_json::to_vec(&payload).unwrap_or_default(),
        };
        let env = Envelope {
            payload: Some(envelope::Payload::EventPublish(ev)),
            ..Default::default()
        };
        self.send_raw_frame(&tx, env, "kernel");
    }

    /// Battery level/charging changed (Kotlin debounces the raw
    /// ACTION_BATTERY_CHANGED spam) — publish as a device event so the host
    /// sees telemetry without polling `device.battery`.
    pub fn push_battery_status(&self, level_percent: u8, charging: bool) {
        let Some(tx) = self.live_channel("battery") else {
            tracing::warn!("battery: no live connection, dropping event");
            return;
        };
        let payload = serde_json::json!({
            "level_percent": level_percent,
            "charging": charging,
        });
        let ev = vynkor_wire::proto::vynkor::EventPublish {
            event_type: "battery_status".into(),
            payload_json: serde_json::to_vec(&payload).unwrap_or_default(),
        };
        let env = Envelope {
            payload: Some(envelope::Payload::EventPublish(ev)),
            ..Default::default()
        };
        self.send_raw_frame(&tx, env, "kernel");
    }

    /// A slow location fix is ready (push path) — publish as a device event.
    pub fn push_geo_update(&self, loc: Location) {
        let Some(tx) = self.live_channel("geo") else {
            tracing::warn!("geo: no live connection, dropping");
            return;
        };
        let payload = serde_json::json!({
            "lat": loc.lat,
            "lon": loc.lon,
            "accuracy_m": loc.accuracy_m,
        });
        let ev = vynkor_wire::proto::vynkor::EventPublish {
            event_type: "geo_update".into(),
            payload_json: serde_json::to_vec(&payload).unwrap_or_default(),
        };
        let env = Envelope {
            payload: Some(envelope::Payload::EventPublish(ev)),
            ..Default::default()
        };
        self.send_raw_frame(&tx, env, "kernel");
    }
}

impl Agent {
    fn register_params(&self) -> RegisterParams {
        RegisterParams {
            device_id: self.config.device_id.clone(),
            caps: self.config.capabilities.clone(),
            jwt_token: lock(&self.current_jwt).clone(),
            device_secret: (!self.config.device_secret.is_empty())
                .then(|| self.config.device_secret.clone()),
            cert_pem: (!self.config.cert_pem.is_empty()).then(|| self.config.cert_pem.clone()),
            os_version: self.config.os_version.clone(),
            arch: self.config.arch.clone(),
            user_id: self.config.user_id.clone(),
        }
    }

    async fn run(self: Arc<Self>, mut stop_rx: watch::Receiver<bool>) {
        let caps = self.config.capabilities.clone();
        spawn_device_loop(Arc::clone(&self), caps, stop_rx.clone());
        while !*stop_rx.borrow() {
            if stop_rx.changed().await.is_err() {
                break;
            }
        }
    }

    fn live_channel(&self, cap: &str) -> Option<mpsc::Sender<Outbound>> {
        lock(&self.caps).get(cap).cloned()
    }

    fn next_action_id(&self) -> String {
        let seq = self.action_seq.fetch_add(1, Ordering::Relaxed);
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        format!("act-{ts}-{seq}")
    }

    /// Sends one envelope and waits for the reply filed under `id`.
    fn round_trip(
        &self,
        id: &str,
        target: &str,
        payload: envelope::Payload,
        timeout_ms: u32,
    ) -> ActionReply {
        let (tx, rx) = std::sync::mpsc::channel::<ActionReply>();
        lock(&self.pending).insert(id.to_string(), tx);
        // R-05: the size check inside keeps an oversized frame from tearing
        // the connection down mid-flight
        if let Err(error) = self.send_chat_envelope(target, payload) {
            self.take_pending(id);
            return ActionReply {
                status: ActionReplyStatus::Local,
                data_json: Vec::new(),
                error,
            };
        }
        let timeout = if timeout_ms == 0 {
            Duration::from_secs(30) + REQUEST_TIMEOUT_MARGIN
        } else {
            Duration::from_millis(timeout_ms as u64) + REQUEST_TIMEOUT_MARGIN
        };
        match rx.recv_timeout(timeout) {
            Ok(reply) => reply,
            Err(RecvTimeoutError::Timeout) => {
                self.take_pending(id);
                ActionReply {
                    status: ActionReplyStatus::Timeout,
                    data_json: Vec::new(),
                    error: "request timed out".into(),
                }
            }
            Err(RecvTimeoutError::Disconnected) => ActionReply {
                status: ActionReplyStatus::Local,
                data_json: Vec::new(),
                error: "connection dropped".into(),
            },
        }
    }

    fn take_pending(&self, action_id: &str) -> Option<StdSender<ActionReply>> {
        lock(&self.pending).remove(action_id)
    }

    /// Encode + size-check + queue one envelope on the chat connection.
    fn send_chat_envelope(&self, target: &str, payload: envelope::Payload) -> Result<(), String> {
        let env = Envelope {
            payload: Some(payload),
            ..Default::default()
        };
        let mut bytes = Vec::new();
        env.encode(&mut bytes)
            .map_err(|_| "encode request".to_string())?;
        check_payload_size(&bytes).map_err(|e| format!("request rejected: {e}"))?;
        let out = self
            .live_channel(CHAT_CAP)
            .ok_or_else(|| "no live chat connection to host".to_string())?;
        out.try_send(Outbound {
            frame: build_frame(target, 0, bytes),
        })
        .map_err(|_| "send queue full".to_string())
    }

    fn close_session(&self, action_id: &str) {
        let close = SessionClose {
            action_id: action_id.to_string(),
            reason: "client closed".into(),
        };
        if let Err(e) = self.send_chat_envelope("kernel", envelope::Payload::SessionClose(close)) {
            tracing::warn!(action_id, error = %e, "stream close not sent");
        }
    }

    /// Routes an `ActionResponse` for a streaming request; false when
    /// `action_id` is not a stream (the caller falls back to `pending`).
    fn route_stream_response(&self, resp: &vynkor_wire::proto::vynkor::ActionResponse) -> bool {
        let ok = resp.status == ActionStatus::ActionOk as i32;
        let mut streams = lock(&self.streams);
        let Some(entry) = streams.get_mut(&resp.action_id) else {
            return false;
        };
        if ok && entry.cancelled {
            streams.remove(&resp.action_id);
            drop(streams);
            self.close_session(&resp.action_id);
        } else if ok {
            entry.accepted = true;
            let listener = Arc::clone(&entry.listener);
            drop(streams);
            notify_stream(&listener, |l| l.on_accepted(resp.data_json.clone()));
        } else if let Some(entry) = streams.remove(&resp.action_id) {
            drop(streams);
            if !entry.cancelled {
                let reply = ActionReply {
                    status: map_action_status(resp.status),
                    data_json: resp.data_json.clone(),
                    error: resp.error.clone(),
                };
                notify_stream(&entry.listener, |l| l.on_failed(reply));
            }
        }
        true
    }

    /// Ends every open stream with `on_failed` — connection gone.
    fn purge_streams(&self) {
        let drained: Vec<StreamEntry> = lock(&self.streams).drain().map(|(_, e)| e).collect();
        for entry in drained.into_iter().filter(|e| !e.cancelled) {
            notify_stream(&entry.listener, |l| {
                l.on_failed(ActionReply {
                    status: ActionReplyStatus::Local,
                    data_json: Vec::new(),
                    error: "connection dropped".into(),
                })
            });
        }
    }

    fn notify_state(&self, connected: bool) {
        let Some(observer) = lock(&self.observer).clone() else {
            return;
        };
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            observer.on_state_changed(connected);
        }));
    }

    fn notify_status(&self, status: ConnectionStatus) {
        let Some(observer) = lock(&self.observer).clone() else {
            return;
        };
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            observer.on_status(status);
        }));
    }

    /// Queue one frame onto a live cap connection, accounting drops.
    /// Returns false when the frame was not queued. Never blocks: a full
    /// queue drops the frame (R-09) instead of stalling the push path.
    fn enqueue_outbound(&self, tx: &mpsc::Sender<Outbound>, frame: Frame) -> bool {
        if let Err(e) = check_payload_size(&frame.payload) {
            let total = self.dropped_outbound.fetch_add(1, Ordering::Relaxed) + 1;
            tracing::warn!(total_dropped = total, error = %e, "outbound payload too large, dropping");
            return false;
        }
        match tx.try_send(Outbound { frame }) {
            Ok(()) => true,
            Err(e) => {
                let total = self.dropped_outbound.fetch_add(1, Ordering::Relaxed) + 1;
                tracing::warn!(total_dropped = total, error = %e, "outbound queue full, dropping frame");
                false
            }
        }
    }

    /// Drop all in-flight request waiters. Called when the connection dies
    /// and on stop(): blocked `request()` callers wake up immediately with
    /// `Disconnected` instead of waiting out their full timeout.
    fn purge_pending(&self) {
        let mut pending = lock(&self.pending);
        if pending.is_empty() {
            return;
        }
        let n = pending.len();
        pending.clear();
        tracing::info!(purged = n, "pending requests released");
    }

    fn send_raw_frame(&self, tx: &mpsc::Sender<Outbound>, env: Envelope, target: &str) {
        let mut payload = Vec::new();
        if env.encode(&mut payload).is_err() {
            tracing::error!(target, "encode push frame");
            return;
        }
        let frame = build_frame(target, 0, payload);
        self.enqueue_outbound(tx, frame);
    }

    // ---- provider accessors (caps dispatch) ----

    pub(crate) fn battery_provider(&self) -> Option<Arc<dyn BatteryProvider>> {
        lock(&self.battery).clone()
    }

    pub(crate) fn location_provider(&self) -> Option<Arc<dyn LocationProvider>> {
        lock(&self.location).clone()
    }

    pub(crate) fn clipboard_provider(&self) -> Option<Arc<dyn ClipboardProvider>> {
        lock(&self.clipboard).clone()
    }

    pub(crate) fn contacts_provider(&self) -> Option<Arc<dyn ContactsProvider>> {
        lock(&self.contacts).clone()
    }

    pub(crate) fn speaker_provider(&self) -> Option<Arc<dyn SpeakerSink>> {
        lock(&self.speaker).clone()
    }

    pub(crate) fn device_info_provider(&self) -> Option<Arc<dyn DeviceInfoProvider>> {
        lock(&self.device_info).clone()
    }

    pub(crate) fn wifi_provider(&self) -> Option<Arc<dyn WifiProvider>> {
        lock(&self.wifi).clone()
    }

    pub(crate) fn bluetooth_provider(&self) -> Option<Arc<dyn BluetoothProvider>> {
        lock(&self.bluetooth).clone()
    }

    pub(crate) fn dnd_provider(&self) -> Option<Arc<dyn DndProvider>> {
        lock(&self.dnd).clone()
    }

    pub(crate) fn ringer_provider(&self) -> Option<Arc<dyn RingerProvider>> {
        lock(&self.ringer).clone()
    }

    pub(crate) fn brightness_provider(&self) -> Option<Arc<dyn BrightnessProvider>> {
        lock(&self.brightness).clone()
    }

    pub(crate) fn flashlight_provider(&self) -> Option<Arc<dyn FlashlightProvider>> {
        lock(&self.flashlight).clone()
    }

    pub(crate) fn launcher_provider(&self) -> Option<Arc<dyn LauncherProvider>> {
        lock(&self.launcher).clone()
    }

    pub(crate) fn sms_provider(&self) -> Option<Arc<dyn SmsProvider>> {
        lock(&self.sms).clone()
    }

    pub(crate) fn calls_provider(&self) -> Option<Arc<dyn CallsProvider>> {
        lock(&self.calls).clone()
    }

    pub(crate) fn calendar_provider(&self) -> Option<Arc<dyn CalendarProvider>> {
        lock(&self.calendar).clone()
    }

    pub(crate) fn speaker_push_pcm_internal(
        &self,
        pcm: Vec<u8>,
        sample_rate: u32,
        eos: bool,
    ) -> u64 {
        let len = pcm.len() as u64;
        if len == 0 && !eos {
            return 0;
        }
        if sample_rate != 0 {
            self.speaker_sample_rate
                .store(sample_rate, Ordering::Relaxed);
        }
        if len > 0 {
            let mut prod = lock(&self.speaker_ring_prod);
            let n = prod.slots().min(pcm.len());
            let pushed = match prod.write_chunk_uninit(n) {
                Ok(chunk) => chunk.fill_from_iter(pcm),
                Err(_) => 0,
            };
            self.speaker_pending_bytes
                .fetch_add(pushed, Ordering::Relaxed);
            if pushed as u64 != len {
                tracing::warn!(pushed, total = len, "speaker ring full, dropping");
            }
        }
        if eos {
            self.speaker_eos.store(true, Ordering::Relaxed);
        }
        len
    }

    pub(crate) fn decode_opus_cached(
        &self,
        stream_id: u32,
        data: &[u8],
        sample_rate: u32,
    ) -> Result<Vec<u8>, String> {
        let sr = if sample_rate == 0 { 24000 } else { sample_rate };
        let mut decoders = lock(&self.opus_decoders);
        let dec = match decoders.entry(stream_id) {
            std::collections::hash_map::Entry::Occupied(e) => e.into_mut(),
            std::collections::hash_map::Entry::Vacant(v) => v.insert(
                opus::Decoder::new(sr, opus::Channels::Mono)
                    .map_err(|e| format!("opus init: {e}"))?,
            ),
        };
        let mut pcm = vec![0i16; 5760];
        let samples = dec
            .decode(data, &mut pcm, false)
            .map_err(|e| format!("opus decode: {e}"))?;
        pcm.truncate(samples);
        let mut out = Vec::with_capacity(samples * 2);
        for s in pcm {
            out.extend_from_slice(&s.to_le_bytes());
        }
        Ok(out)
    }

    /// Forget a finished (EOS) opus stream's decoder state.
    pub(crate) fn drop_opus_decoder(&self, stream_id: u32) {
        lock(&self.opus_decoders).remove(&stream_id);
    }

    pub(crate) fn speaker_pop_pcm_internal(&self, max_bytes: u64) -> Vec<u8> {
        let mut cons = lock(&self.speaker_ring_cons);
        let n = cons.slots().min(max_bytes as usize);
        let mut out = Vec::with_capacity(n);
        if let Ok(chunk) = cons.read_chunk(n) {
            let (a, b) = chunk.as_slices();
            out.extend_from_slice(a);
            out.extend_from_slice(b);
            chunk.commit_all();
        }
        if !out.is_empty() {
            self.speaker_pending_bytes
                .fetch_sub(out.len(), Ordering::Relaxed);
        }
        out
    }

    pub(crate) fn speaker_pending_bytes_get_internal(&self) -> u64 {
        self.speaker_pending_bytes.load(Ordering::Relaxed) as u64
    }

    pub(crate) fn speaker_eos_get_internal(&self) -> bool {
        self.speaker_eos.load(Ordering::Relaxed)
    }

    pub(crate) fn speaker_sample_rate_get_internal(&self) -> u32 {
        self.speaker_sample_rate.load(Ordering::Relaxed)
    }

    pub(crate) fn speaker_clear_internal(&self) {
        let mut cons = lock(&self.speaker_ring_cons);
        let n = cons.slots();
        if let Ok(chunk) = cons.read_chunk(n) {
            chunk.commit_all();
        }
        self.speaker_pending_bytes.store(0, Ordering::Relaxed);
        self.speaker_eos.store(false, Ordering::Relaxed);
    }

    // ---- inbound dispatch ----

    /// Handle one host→device frame on a capability connection. Provider
    /// calls (UniFFI → JVM) and speaker playback run on blocking threads so a
    /// slow capability can never stall this read loop (R-08).
    async fn dispatch_inbound(
        self: &Arc<Self>,
        frame: &Frame,
        cap: &str,
        out: &mpsc::Sender<Outbound>,
    ) {
        if frame.flags & FLAG_RAW_BINARY != 0 {
            let agent = Arc::clone(self);
            let payload = frame.payload.as_ref().to_vec();
            let cap_owned = cap.to_string();
            tokio::task::spawn_blocking(move || {
                crate::caps::audio::handle_raw_inbound(&agent, &payload, &cap_owned);
            });
            return;
        }
        let Ok(env) = Envelope::decode(frame.payload.as_ref()) else {
            tracing::warn!(cap, target = %target_str(frame), "undecodable inbound frame");
            return;
        };
        match env.payload {
            Some(envelope::Payload::Ping(p)) => {
                let pong = vynkor_wire::proto::vynkor::Pong {
                    original_timestamp: p.timestamp,
                    ..Default::default()
                };
                let resp = Envelope {
                    message_id: env.message_id,
                    payload: Some(envelope::Payload::Pong(pong)),
                    ..Default::default()
                };
                self.reply(out, resp);
            }
            Some(envelope::Payload::ActionRequest(req)) => {
                let agent = Arc::clone(self);
                let out = out.clone();
                let cap_name = cap.to_string();
                tokio::task::spawn_blocking(move || {
                    let resp_env = caps::handle_action_request(&agent, &cap_name, req);
                    agent.reply(&out, resp_env);
                });
            }
            Some(envelope::Payload::ActionResponse(resp)) if self.route_stream_response(&resp) => {}
            Some(envelope::Payload::ActionResponseChunk(chunk)) => {
                let listener = lock(&self.streams)
                    .get(&chunk.action_id)
                    .filter(|e| !e.cancelled)
                    .map(|e| Arc::clone(&e.listener));
                match listener {
                    Some(l) => notify_stream(&l, |l| l.on_chunk(chunk.seq, chunk.chunk)),
                    None => {
                        tracing::trace!(action_id = %chunk.action_id, "chunk for no live stream")
                    }
                }
            }
            Some(envelope::Payload::ActionStreamAbort(abort)) => {
                if let Some(entry) = lock(&self.streams).remove(&abort.action_id) {
                    if !entry.cancelled {
                        notify_stream(&entry.listener, |l| {
                            l.on_failed(ActionReply {
                                status: ActionReplyStatus::StreamBackpressure,
                                data_json: Vec::new(),
                                error: abort.reason,
                            })
                        });
                    }
                }
            }
            Some(envelope::Payload::SessionClose(close))
                if lock(&self.streams).contains_key(&close.action_id) =>
            {
                if let Some(entry) = lock(&self.streams).remove(&close.action_id) {
                    if !entry.cancelled {
                        notify_stream(&entry.listener, |l| l.on_closed(close.reason));
                    }
                }
            }
            Some(envelope::Payload::ActionResponse(resp)) => {
                if let Some(tx) = self.take_pending(&resp.action_id) {
                    tracing::info!(
                        action_id = %resp.action_id,
                        status = resp.status,
                        data_len = resp.data_json.len(),
                        error = %resp.error,
                        "action response resolved"
                    );
                    let _ = tx.send(ActionReply {
                        status: map_action_status(resp.status),
                        data_json: resp.data_json,
                        error: resp.error,
                    });
                } else {
                    tracing::warn!(
                        action_id = %resp.action_id,
                        "unsolicited action response, dropping"
                    );
                }
            }
            Some(envelope::Payload::KernelCommandAck(ack)) => {
                if let Some(tx) = self.take_pending(&ack.command_id) {
                    let _ = tx.send(ActionReply {
                        status: match CommandStatus::try_from(ack.status) {
                            Ok(CommandStatus::CommandOk) => ActionReplyStatus::Ok,
                            Ok(CommandStatus::CommandPermissionDenied) => {
                                ActionReplyStatus::PermissionDenied
                            }
                            _ => ActionReplyStatus::Error,
                        },
                        data_json: ack.data_json,
                        error: ack.error,
                    });
                }
            }
            Some(envelope::Payload::AudioStreamChunk(chunk)) => {
                if cap != "speaker" {
                    tracing::warn!(cap, "audio stream to non-speaker, dropping");
                    return;
                }
                let agent = Arc::clone(self);
                tokio::task::spawn_blocking(move || {
                    crate::caps::audio::handle_chunk(&agent, chunk);
                });
            }
            Some(envelope::Payload::SessionClose(_)) => {
                tracing::info!(cap, "host closed session");
            }
            _ => {
                tracing::trace!(cap, target = %target_str(frame), "unhandled inbound frame");
            }
        }
    }

    fn reply(&self, out: &mpsc::Sender<Outbound>, env: Envelope) {
        let mut payload = Vec::new();
        if env.encode(&mut payload).is_err() {
            return;
        }
        let frame = build_frame("kernel", 0, payload);
        self.enqueue_outbound(out, frame);
    }
}

fn spawn_device_loop(agent: Arc<Agent>, caps: Vec<String>, stop_rx: watch::Receiver<bool>) {
    tokio::spawn(async move {
        device_loop(agent, caps, stop_rx).await;
    });
}

/// Listener callbacks cross into Kotlin; a throwing one must not take the
/// inbound loop down with it (same guard as the observer callbacks).
fn notify_stream(listener: &Arc<dyn StreamListener>, f: impl FnOnce(&dyn StreamListener)) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(listener.as_ref())));
}

fn map_action_status(status: i32) -> ActionReplyStatus {
    match status {
        s if s == ActionStatus::ActionOk as i32 => ActionReplyStatus::Ok,
        s if s == ActionStatus::ActionError as i32 => ActionReplyStatus::Error,
        s if s == ActionStatus::ActionTimeout as i32 => ActionReplyStatus::Timeout,
        s if s == ActionStatus::ActionPermissionDeny as i32 => ActionReplyStatus::PermissionDenied,
        s if s == ActionStatus::ActionNotFound as i32 => ActionReplyStatus::NotFound,
        s if s == ActionStatus::ActionQuotaExceeded as i32 => ActionReplyStatus::QuotaExceeded,
        s if s == ActionStatus::ActionStreamBackpressure as i32 => {
            ActionReplyStatus::StreamBackpressure
        }
        _ => ActionReplyStatus::Error,
    }
}

fn init_tracing() {
    use std::sync::Once;
    use tracing_subscriber::layer::SubscriberExt;
    use tracing_subscriber::util::SubscriberInitExt;
    static INIT: Once = Once::new();
    INIT.call_once(|| {
        let filter = tracing_subscriber::EnvFilter::try_from_default_env()
            .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info"));
        let subscriber = tracing_subscriber::registry().with(filter);
        #[cfg(target_os = "android")]
        if let Ok(layer) = tracing_android::layer("vynkor") {
            let _ = subscriber.with(layer).try_init();
        }
        #[cfg(not(target_os = "android"))]
        let _ = subscriber
            .with(tracing_subscriber::fmt::layer().with_writer(std::io::stderr))
            .try_init();
    });
}

async fn device_loop(agent: Arc<Agent>, caps: Vec<String>, mut stop_rx: watch::Receiver<bool>) {
    let mut backoff = BACKOFF_INITIAL;
    loop {
        if agent.shutdown.load(Ordering::SeqCst) || *stop_rx.borrow() {
            return;
        }
        let started = tokio::time::Instant::now();
        let caps_clone = caps.clone();
        match device_cycle(agent.clone(), caps_clone).await {
            Ok(()) => {
                tracing::info!(device_id = %agent.config.device_id, "device connection closed")
            }
            Err(AgentError::Shutdown) => return,
            Err(e) => {
                tracing::warn!(device_id = %agent.config.device_id, error = %e, "device connection failed");
                agent.notify_status(ConnectionStatus::ReachabilityFailed {
                    reason: e.to_string(),
                });
            }
        }
        backoff = next_backoff(backoff, started.elapsed());
        let deadline = tokio::time::Instant::now() + backoff;
        loop {
            tokio::select! {
                _ = tokio::time::sleep_until(deadline) => break,
                changed = stop_rx.changed() => {
                    if changed.is_err() || *stop_rx.borrow() { return; }
                }
            }
        }
    }
}

fn next_backoff(current: Duration, session_lived: Duration) -> Duration {
    if session_lived >= BACKOFF_RESET_AFTER {
        BACKOFF_INITIAL
    } else {
        (current * 2).min(BACKOFF_MAX)
    }
}

async fn device_cycle(agent: Arc<Agent>, caps: Vec<String>) -> Result<(), AgentError> {
    let params = agent.register_params();
    let conn = DeviceConn::connect_and_register(&agent.config.host_url, &params).await?;
    let session_key = conn.session_key();
    let (mut read, mut write, _) = conn.into_parts();

    let (out_tx, out_rx) = mpsc::channel::<Outbound>(256);
    {
        let mut map = lock(&agent.caps);
        for cap in &caps {
            map.insert(cap.clone(), out_tx.clone());
        }
    }
    agent.dropped_outbound.store(0, Ordering::Relaxed);
    let prev_live = agent.live.fetch_add(1, Ordering::Relaxed);
    *lock(&agent.state) = AgentState::Connected;
    if prev_live == 0 {
        agent.notify_state(true);
    }

    let write_task = tokio::spawn(async move {
        use futures_util::SinkExt;
        let mut rx = out_rx;
        while let Some(Outbound { mut frame }) = rx.recv().await {
            if let Some(key) = &session_key {
                crate::protocol::arm_mac(&mut frame, key);
            }
            if write
                .send(tokio_tungstenite::tungstenite::Message::Binary(
                    crate::protocol::frame_to_bytes(&frame).into(),
                ))
                .await
                .is_err()
            {
                break;
            }
        }
    });

    let ping_task = spawn_ping_task(out_tx.clone());

    let result = loop {
        use futures_util::StreamExt;
        let msg = match tokio::time::timeout(READ_DEADLINE, read.next()).await {
            Err(_elapsed) => break Err(AgentError::Ws("read deadline exceeded".into())),
            Ok(m) => m,
        };
        let frame = match msg {
            Some(Ok(tokio_tungstenite::tungstenite::Message::Binary(data))) => {
                let mut f = match crate::protocol::parse_frame(&data) {
                    Ok(f) => f,
                    Err(e) => break Err(e),
                };
                if let Err(e) = crate::protocol::verify_inbound(&mut f, session_key.as_ref()) {
                    break Err(e);
                }
                f
            }
            Some(Ok(tokio_tungstenite::tungstenite::Message::Close(_))) | None => {
                break Err(AgentError::Ws("websocket closed".into()));
            }
            Some(Ok(_)) => continue,
            Some(Err(e)) => break Err(AgentError::from(e)),
        };
        if frame.flags & FLAG_RAW_BINARY != 0 {
            let target = target_str(&frame);
            tracing::trace!(target = %target, flags = frame.flags, payload_len = frame.payload.len(), "raw binary frame received");
            let cap = target.split_once('.').map(|(_, c)| c).unwrap_or("speaker");
            let agent_c = Arc::clone(&agent);
            let payload = frame.payload.as_ref().to_vec();
            let cap_owned = cap.to_string();
            tokio::task::spawn_blocking(move || {
                crate::caps::audio::handle_raw_inbound(&agent_c, &payload, &cap_owned);
            });
        } else if is_kernel_routed(&frame) {
            let target = target_str(&frame);
            let mut cap = target
                .split_once('.')
                .map(|(_, c)| c.to_string())
                .unwrap_or_default();
            if cap.is_empty() {
                if let Ok(env) = Envelope::decode(frame.payload.as_ref()) {
                    if let Some(envelope::Payload::ActionRequest(req)) = env.payload {
                        if let Some((_, c)) = req.action.split_once('.') {
                            cap = c.to_string();
                        }
                    }
                }
            }
            if cap.is_empty() {
                cap = caps.first().cloned().unwrap_or_default();
            }
            agent.dispatch_inbound(&frame, &cap, &out_tx).await;
        } else {
            let target = target_str(&frame);
            tracing::trace!(device_id = %agent.config.device_id, target = %target, "device-traffic frame");
        }
    };

    write_task.abort();
    ping_task.abort();
    let prev_live = agent.live.fetch_sub(1, Ordering::Relaxed);
    {
        let mut map = lock(&agent.caps);
        for cap in &caps {
            map.remove(cap);
        }
    }
    agent.purge_pending();
    agent.purge_streams();
    // Streams cut mid-utterance never deliver their EOS; drop their decoders.
    lock(&agent.opus_decoders).clear();
    let dropped = agent.dropped_outbound.swap(0, Ordering::Relaxed);
    if dropped > 0 {
        tracing::warn!(device_id = %agent.config.device_id, dropped, "outbound frames dropped during session");
    }
    if prev_live == 1 {
        *lock(&agent.state) = AgentState::Disconnected;
        agent.notify_state(false);
    }
    result
}

/// Periodic Ping envelopes onto a live connection; exits when the outbound
/// queue dies (session over) and never blocks on a full queue.
fn spawn_ping_task(out_tx: mpsc::Sender<Outbound>) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(PING_INTERVAL);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ticker.tick().await; // Interval fires immediately once; skip that
        loop {
            ticker.tick().await;
            let ts = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            let env = Envelope {
                payload: Some(envelope::Payload::Ping(vynkor_wire::proto::vynkor::Ping {
                    timestamp: ts,
                })),
                ..Default::default()
            };
            let mut payload = Vec::new();
            if env.encode(&mut payload).is_err() {
                continue;
            }
            match out_tx.try_send(Outbound {
                frame: build_frame("kernel", 0, payload),
            }) {
                Ok(()) => {}
                Err(mpsc::error::TrySendError::Full(_)) => continue,
                Err(mpsc::error::TrySendError::Closed(_)) => return,
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use vynkor_wire::framing::MAX_PAYLOAD_SIZE;
    use vynkor_wire::proto::vynkor::ActionStatus as Status;

    fn test_config() -> AgentConfig {
        AgentConfig {
            host_url: "ws://127.0.0.1:9".into(),
            jwt_token: String::new(),
            device_secret: String::new(),
            cert_pem: String::new(),
            device_id: "test-device".into(),
            capabilities: Vec::new(),
            os_version: "14".into(),
            arch: "x86_64".into(),
            user_id: "default".into(),
        }
    }

    #[test]
    fn restart_after_stop_resets_shutdown_flag() {
        let agent = Arc::new(Agent::new(test_config()));
        Arc::clone(&agent).start();
        agent.stop();
        assert!(agent.shutdown.load(Ordering::SeqCst));
        assert!(matches!(*lock(&agent.state), AgentState::Stopped));

        Arc::clone(&agent).start();
        assert!(
            !agent.shutdown.load(Ordering::SeqCst),
            "start() must clear the latched shutdown flag (R-07)"
        );
        agent.stop();
        assert!(matches!(*lock(&agent.state), AgentState::Stopped));
    }

    /// Records listener callbacks in order.
    #[derive(Default)]
    struct Recorder(Mutex<Vec<String>>);

    impl StreamListener for Recorder {
        fn on_accepted(&self, data_json: Vec<u8>) {
            lock(&self.0).push(format!("accepted:{}", String::from_utf8_lossy(&data_json)));
        }
        fn on_chunk(&self, seq: u32, chunk: Vec<u8>) {
            lock(&self.0).push(format!("chunk{seq}:{}", String::from_utf8_lossy(&chunk)));
        }
        fn on_closed(&self, reason: String) {
            lock(&self.0).push(format!("closed:{reason}"));
        }
        fn on_failed(&self, reply: ActionReply) {
            lock(&self.0).push(format!("failed:{}", reply.error));
        }
    }

    fn inbound(payload: envelope::Payload) -> Frame {
        let env = Envelope {
            payload: Some(payload),
            ..Default::default()
        };
        let mut bytes = Vec::new();
        env.encode(&mut bytes).unwrap();
        build_frame("device", 0, bytes)
    }

    fn ok(id: &str, data: &str) -> envelope::Payload {
        envelope::Payload::ActionResponse(vynkor_wire::proto::vynkor::ActionResponse {
            action_id: id.into(),
            status: ActionStatus::ActionOk as i32,
            data_json: data.as_bytes().to_vec(),
            error: String::new(),
        })
    }

    /// Stream entry as request_stream leaves it, without needing a live
    /// connection to send the request on.
    fn open_stream(agent: &Agent, id: &str) -> Arc<Recorder> {
        let rec = Arc::new(Recorder::default());
        lock(&agent.streams).insert(
            id.into(),
            StreamEntry {
                listener: rec.clone(),
                accepted: false,
                cancelled: false,
            },
        );
        rec
    }

    #[tokio::test]
    async fn stream_frames_reach_the_listener_in_order() {
        let agent = Arc::new(Agent::new(test_config()));
        let (out, _rx) = mpsc::channel(8);
        let rec = open_stream(&agent, "s1");
        for p in [
            ok("s1", "{}"),
            envelope::Payload::ActionResponseChunk(
                vynkor_wire::proto::vynkor::ActionResponseChunk {
                    action_id: "s1".into(),
                    seq: 0,
                    chunk: b"hi".to_vec(),
                },
            ),
            envelope::Payload::SessionClose(SessionClose {
                action_id: "s1".into(),
                reason: "done".into(),
            }),
        ] {
            agent.dispatch_inbound(&inbound(p), CHAT_CAP, &out).await;
        }
        assert_eq!(
            *lock(&rec.0),
            vec!["accepted:{}", "chunk0:hi", "closed:done"]
        );
        assert!(lock(&agent.streams).is_empty());
    }

    #[tokio::test]
    async fn kernel_command_ack_resolves_the_waiting_call() {
        let agent = Arc::new(Agent::new(test_config()));
        let (out, _rx) = mpsc::channel(8);
        for (id, status, denied) in [
            ("c1", CommandStatus::CommandOk, false),
            ("c2", CommandStatus::CommandPermissionDenied, true),
        ] {
            let (tx, rx) = std::sync::mpsc::channel();
            lock(&agent.pending).insert(id.into(), tx);
            let ack =
                envelope::Payload::KernelCommandAck(vynkor_wire::proto::vynkor::KernelCommandAck {
                    command_id: id.into(),
                    status: status as i32,
                    data_json: b"[]".to_vec(),
                    error: String::new(),
                });
            agent.dispatch_inbound(&inbound(ack), CHAT_CAP, &out).await;
            let reply = rx.try_recv().expect("resolved");
            assert_eq!(
                matches!(reply.status, ActionReplyStatus::PermissionDenied),
                denied
            );
            assert_eq!(reply.data_json, b"[]");
        }
        assert!(lock(&agent.pending).is_empty());
    }

    #[test]
    fn kernel_command_without_a_connection_fails_locally() {
        let agent = Agent::new(test_config());
        let reply = agent.kernel_command("list_plugins".into(), 50);
        assert!(matches!(reply.status, ActionReplyStatus::Local));
        assert!(lock(&agent.pending).is_empty());
    }

    #[tokio::test]
    async fn stream_error_reply_and_abort_fail_the_listener() {
        let agent = Arc::new(Agent::new(test_config()));
        let (out, _rx) = mpsc::channel(8);
        let rec = open_stream(&agent, "s2");
        let err = envelope::Payload::ActionResponse(vynkor_wire::proto::vynkor::ActionResponse {
            action_id: "s2".into(),
            status: ActionStatus::ActionError as i32,
            data_json: Vec::new(),
            error: "provider returned HTTP 401".into(),
        });
        agent.dispatch_inbound(&inbound(err), CHAT_CAP, &out).await;
        assert_eq!(*lock(&rec.0), vec!["failed:provider returned HTTP 401"]);

        let rec = open_stream(&agent, "s3");
        agent
            .dispatch_inbound(&inbound(ok("s3", "{}")), CHAT_CAP, &out)
            .await;
        let abort =
            envelope::Payload::ActionStreamAbort(vynkor_wire::proto::vynkor::ActionStreamAbort {
                action_id: "s3".into(),
                reason: "idle".into(),
            });
        agent
            .dispatch_inbound(&inbound(abort), CHAT_CAP, &out)
            .await;
        assert_eq!(*lock(&rec.0), vec!["accepted:{}", "failed:idle"]);
        assert!(lock(&agent.streams).is_empty());
    }

    #[tokio::test]
    async fn cancel_before_acceptance_stays_silent_and_drops_the_entry() {
        let agent = Arc::new(Agent::new(test_config()));
        let (out, _rx) = mpsc::channel(8);
        let rec = open_stream(&agent, "s4");
        agent.cancel_stream("s4".into());
        assert!(
            lock(&agent.streams).contains_key("s4"),
            "kept until acceptance to close it then"
        );
        agent
            .dispatch_inbound(&inbound(ok("s4", "{}")), CHAT_CAP, &out)
            .await;
        assert!(
            lock(&rec.0).is_empty(),
            "a cancelled stream reports nothing"
        );
        assert!(lock(&agent.streams).is_empty());
    }

    #[test]
    fn dropped_connection_fails_open_streams_and_unsent_request_fails_locally() {
        let agent = Arc::new(Agent::new(test_config()));
        let rec = open_stream(&agent, "s5");
        agent.purge_streams();
        assert_eq!(*lock(&rec.0), vec!["failed:connection dropped"]);

        // no connection at all: fails before request_stream returns
        let rec = Arc::new(Recorder::default());
        let id = agent.request_stream(
            "kernel".into(),
            "chat_completion".into(),
            b"{}".to_vec(),
            0,
            rec.clone(),
        );
        assert!(!id.is_empty());
        assert_eq!(
            *lock(&rec.0),
            vec!["failed:no live chat connection to host"]
        );
        assert!(lock(&agent.streams).is_empty());
    }

    #[test]
    fn purge_pending_releases_waiters() {
        let agent = Arc::new(Agent::new(test_config()));
        let (tx, rx) = std::sync::mpsc::channel::<ActionReply>();
        lock(&agent.pending).insert("act-1".into(), tx);

        agent.purge_pending();

        assert!(lock(&agent.pending).is_empty());
        // sender dropped → the blocked request() wakes up as Disconnected
        match rx.recv_timeout(Duration::from_millis(100)) {
            Err(RecvTimeoutError::Disconnected) => {}
            Err(RecvTimeoutError::Timeout) => panic!("sender still alive after purge"),
            Ok(_) => panic!("unexpected reply after purge"),
        }
    }

    #[test]
    fn backoff_grows_on_failures_and_resets_after_healthy_session() {
        let mut b = BACKOFF_INITIAL;
        for _ in 0..10 {
            b = next_backoff(b, Duration::ZERO);
        }
        assert_eq!(b, BACKOFF_MAX, "failures must cap at BACKOFF_MAX");

        // a long-lived session resets to initial
        assert_eq!(next_backoff(b, BACKOFF_RESET_AFTER), BACKOFF_INITIAL);
        // a short-lived session keeps growing
        assert_eq!(
            next_backoff(BACKOFF_INITIAL, Duration::from_secs(1)),
            Duration::from_secs(2)
        );
    }

    #[test]
    fn enqueue_rejects_oversized_payload_and_counts_drop() {
        let agent = Agent::new(test_config());
        let (tx, rx) = mpsc::channel::<Outbound>(1);
        drop(rx); // closed → try_send fails
        let big = build_frame("kernel", 0, vec![0u8; MAX_PAYLOAD_SIZE + 1]);
        assert!(!agent.enqueue_outbound(&tx, big));
        assert_eq!(agent.dropped_outbound.load(Ordering::Relaxed), 1);
    }

    #[test]
    fn maps_action_statuses() {
        assert!(matches!(
            map_action_status(Status::ActionOk as i32),
            ActionReplyStatus::Ok
        ));
        assert!(matches!(
            map_action_status(Status::ActionError as i32),
            ActionReplyStatus::Error
        ));
        assert!(matches!(
            map_action_status(Status::ActionTimeout as i32),
            ActionReplyStatus::Timeout
        ));
        assert!(matches!(
            map_action_status(Status::ActionPermissionDeny as i32),
            ActionReplyStatus::PermissionDenied
        ));
        assert!(matches!(
            map_action_status(Status::ActionNotFound as i32),
            ActionReplyStatus::NotFound
        ));
        assert!(matches!(
            map_action_status(Status::ActionQuotaExceeded as i32),
            ActionReplyStatus::QuotaExceeded
        ));
        assert!(matches!(
            map_action_status(Status::ActionStreamBackpressure as i32),
            ActionReplyStatus::StreamBackpressure
        ));
        assert!(matches!(map_action_status(999), ActionReplyStatus::Error));
    }
}

#[uniffi::export]
impl Agent {
    pub fn speaker_push_pcm(&self, pcm: Vec<u8>, sample_rate: u32, eos: bool) -> u64 {
        self.speaker_push_pcm_internal(pcm, sample_rate, eos)
    }
    pub fn speaker_pop_pcm(&self, max_bytes: u64) -> Vec<u8> {
        self.speaker_pop_pcm_internal(max_bytes)
    }
    pub fn speaker_pending_bytes_get(&self) -> u64 {
        self.speaker_pending_bytes_get_internal()
    }
    pub fn speaker_eos_get(&self) -> bool {
        self.speaker_eos_get_internal()
    }
    pub fn speaker_sample_rate_get(&self) -> u32 {
        self.speaker_sample_rate_get_internal()
    }
    pub fn speaker_clear(&self) {
        self.speaker_clear_internal()
    }
}
