//! Handlers for the extended device-control capabilities (info, wifi,
//! bluetooth, dnd, ringer, brightness, flashlight, launcher, sms, calls,
//! calendar). Each handler maps one host→device ActionRequest onto a Kotlin
//! provider trait and returns the JSON body for the ActionResponse.

use vynkor_wire::proto::vynkor::ActionRequest;

use crate::agent::Agent;

/// Hard ceilings regardless of what the host asks for (payload budget, R-05).
pub const WIFI_SCAN_MAX_LIMIT: u32 = 50;
pub const LAUNCHER_MAX_LIMIT: u32 = 200;
pub const SMS_MAX_LIMIT: u32 = 100;
pub const CALLS_MAX_LIMIT: u32 = 100;
pub const CALENDAR_MAX_LIMIT: u32 = 100;
pub const CALENDAR_MAX_DAYS_AHEAD: u32 = 31;

/// 0 or out-of-ceiling → ceiling; anything inside passes through.
pub(crate) fn clamp_limit(host_limit: u64, max: u32) -> u32 {
    if host_limit == 0 || host_limit > max as u64 {
        max
    } else {
        host_limit as u32
    }
}

fn params(req: &ActionRequest) -> serde_json::Value {
    serde_json::from_slice(&req.params_json).unwrap_or(serde_json::Value::Null)
}

fn str_param(p: &serde_json::Value, key: &str) -> String {
    p.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or_default()
        .to_string()
}

fn u64_param(p: &serde_json::Value, key: &str) -> u64 {
    p.get(key).and_then(|v| v.as_u64()).unwrap_or(0)
}

fn i64_param(p: &serde_json::Value, key: &str) -> i64 {
    p.get(key).and_then(|v| v.as_i64()).unwrap_or(0)
}

// ---------------------------------------------------------------- device.info

pub fn device_info(agent: &Agent) -> Result<serde_json::Value, String> {
    let Some(p) = agent.device_info_provider() else {
        return Err("device info provider not registered".into());
    };
    let info = p.snapshot();
    Ok(serde_json::json!({
        "model": info.model,
        "manufacturer": info.manufacturer,
        "brand": info.brand,
        "android_release": info.android_release,
        "sdk_int": info.sdk_int,
        "locale": info.locale,
        "time_zone": info.time_zone,
        "screen_width_px": info.screen_width_px,
        "screen_height_px": info.screen_height_px,
    }))
}

// ------------------------------------------------------------------- wifi

pub fn wifi(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.wifi_provider() else {
        return Err("wifi provider not registered".into());
    };
    match req.action.as_str() {
        "status" | "" => match p.status() {
            Some(s) => Ok(serde_json::json!({
                "enabled": s.enabled,
                "ssid": s.ssid,
                "ip": s.ip,
                "link_speed_mbps": s.link_speed_mbps,
            })),
            None => Ok(serde_json::json!({ "enabled": false })),
        },
        "scan" => {
            let networks = p.scan();
            let list: Vec<serde_json::Value> = networks
                .into_iter()
                .take(clamp_limit(u64::MAX, WIFI_SCAN_MAX_LIMIT) as usize)
                .map(|n| {
                    serde_json::json!({
                        "ssid": n.ssid,
                        "bssid": n.bssid,
                        "rssi": n.rssi,
                        "secure": n.secure,
                    })
                })
                .collect();
            Ok(serde_json::Value::Array(list))
        }
        other => Err(format!("unknown wifi action `{other}`")),
    }
}

// ---------------------------------------------------------------- bluetooth

pub fn bluetooth(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.bluetooth_provider() else {
        return Err("bluetooth provider not registered".into());
    };
    match req.action.as_str() {
        "status" | "" => match p.status() {
            Some(s) => Ok(serde_json::json!({
                "enabled": s.enabled,
                "adapter_name": s.adapter_name,
            })),
            None => Ok(serde_json::json!({ "enabled": false })),
        },
        "paired" => Ok(serde_json::Value::Array(
            p.paired()
                .into_iter()
                .map(|d| {
                    serde_json::json!({
                        "name": d.name,
                        "address": d.address,
                        "connected": d.connected,
                    })
                })
                .collect(),
        )),
        other => Err(format!("unknown bluetooth action `{other}`")),
    }
}

// ---------------------------------------------------------------- dnd/ringer

pub fn dnd(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.dnd_provider() else {
        return Err("dnd provider not registered".into());
    };
    match req.action.as_str() {
        "get" | "" => Ok(serde_json::json!({ "filter": p.filter() })),
        "set" => {
            let mode = str_param(&params(req), "mode");
            if mode.is_empty() {
                return Err(r#"dnd set requires {"mode": "..."}"#.into());
            }
            if !p.set_filter(mode.clone()) {
                return Err(format!(
                    "failed to set dnd filter `{mode}` (no policy access?)"
                ));
            }
            Ok(serde_json::json!({ "filter": p.filter() }))
        }
        other => Err(format!("unknown dnd action `{other}`")),
    }
}

pub fn ringer(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.ringer_provider() else {
        return Err("ringer provider not registered".into());
    };
    match req.action.as_str() {
        "get" | "" => Ok(serde_json::json!({ "mode": p.mode() })),
        "set" => {
            let mode = str_param(&params(req), "mode");
            if !p.set_mode(mode.clone()) {
                return Err(format!("failed to set ringer mode `{mode}`"));
            }
            Ok(serde_json::json!({ "mode": p.mode() }))
        }
        other => Err(format!("unknown ringer action `{other}`")),
    }
}

// ---------------------------------------------------------------- brightness

pub fn brightness(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.brightness_provider() else {
        return Err("brightness provider not registered".into());
    };
    match req.action.as_str() {
        "get" | "" => Ok(serde_json::json!({
            "level": p.level(),
            "auto": p.auto(),
        })),
        "set" => {
            let p_params = params(req);
            if let Some(auto) = p_params.get("auto").and_then(|v| v.as_bool()) {
                if !p.set_auto(auto) {
                    return Err(
                        "failed to change adaptive brightness (WRITE_SETTINGS denied?)".into(),
                    );
                }
            }
            if let Some(level) = p_params.get("level").and_then(|v| v.as_u64()) {
                if level > 255 {
                    return Err("brightness level must be 0..=255".into());
                }
                if !p.set_level(level as u8) {
                    return Err("failed to set brightness (WRITE_SETTINGS denied?)".into());
                }
            }
            if p_params.get("level").is_none() && p_params.get("auto").is_none() {
                return Err(
                    r#"brightness set requires {"level": 0..255} and/or {"auto": bool}"#.into(),
                );
            }
            Ok(serde_json::json!({
                "level": p.level(),
                "auto": p.auto(),
            }))
        }
        other => Err(format!("unknown brightness action `{other}`")),
    }
}

// ---------------------------------------------------------------- flashlight

pub fn flashlight(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.flashlight_provider() else {
        return Err("flashlight provider not registered".into());
    };
    if !p.available() && !matches!(req.action.as_str(), "get" | "") {
        return Err("no flash unit on this device".into());
    }
    match req.action.as_str() {
        "get" | "" => Ok(serde_json::json!({
            "available": p.available(),
            "on": p.is_on(),
        })),
        "on" => set_torch(p.as_ref(), true),
        "off" => set_torch(p.as_ref(), false),
        "toggle" => set_torch(p.as_ref(), !p.is_on()),
        other => Err(format!("unknown flashlight action `{other}`")),
    }
}

fn set_torch(
    p: &dyn crate::ffi::FlashlightProvider,
    on: bool,
) -> Result<serde_json::Value, String> {
    if !p.set_on(on) {
        return Err("failed to switch torch".into());
    }
    Ok(serde_json::json!({ "on": on }))
}

// ---------------------------------------------------------------- launcher

pub fn launcher(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.launcher_provider() else {
        return Err("launcher provider not registered".into());
    };
    match req.action.as_str() {
        "list" | "" => {
            let limit = clamp_limit(u64_param(&params(req), "limit"), LAUNCHER_MAX_LIMIT);
            let apps: Vec<serde_json::Value> = p
                .apps()
                .into_iter()
                .take(limit as usize)
                .map(|a| serde_json::json!({ "package": a.package_name, "name": a.app_name }))
                .collect();
            Ok(serde_json::Value::Array(apps))
        }
        "open" => {
            let package = str_param(&params(req), "package");
            if package.is_empty() {
                return Err(r#"launcher open requires {"package": "..."}"#.into());
            }
            if !p.launch(package.clone()) {
                return Err(format!("could not open `{package}`"));
            }
            Ok(serde_json::json!({ "ok": true }))
        }
        other => Err(format!("unknown launcher action `{other}`")),
    }
}

// ---------------------------------------------------------------- sms

pub fn sms(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.sms_provider() else {
        return Err("sms provider not registered".into());
    };
    match req.action.as_str() {
        "inbox" | "" => {}
        "send" => {
            let p_params = params(req);
            let to = phone_number_param(&p_params, "to")?;
            let text = str_param(&p_params, "text");
            if text.trim().is_empty() {
                return Err(r#"sms send requires {"text": "..."}"#.into());
            }
            if text.chars().count() > SMS_MAX_CHARS {
                return Err(format!(
                    "sms text is longer than {SMS_MAX_CHARS} characters"
                ));
            }
            return confirmed(
                p.send(to, text),
                serde_json::json!({ "ok": true, "sent": true }),
            );
        }
        other => return Err(format!("unknown sms action `{other}`")),
    }
    let p_params = params(req);
    let query = str_param(&p_params, "query");
    let limit = clamp_limit(u64_param(&p_params, "limit"), SMS_MAX_LIMIT);
    let messages: Vec<serde_json::Value> = p
        .inbox(query, limit)
        .into_iter()
        .map(|m| {
            serde_json::json!({
                "sender": m.sender,
                "body": m.body,
                "timestamp_ms": m.timestamp_ms,
                "time": utc_text(m.timestamp_ms),
            })
        })
        .collect();
    Ok(serde_json::Value::Array(messages))
}

// ---------------------------------------------------------------- calls

pub fn calls(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.calls_provider() else {
        return Err("calls provider not registered".into());
    };
    match req.action.as_str() {
        "recent" | "" => {}
        "dial" => {
            let number = phone_number_param(&params(req), "number")?;
            return confirmed(
                p.dial(number),
                serde_json::json!({ "ok": true, "dialing": true }),
            );
        }
        other => return Err(format!("unknown calls action `{other}`")),
    }
    let limit = clamp_limit(u64_param(&params(req), "limit"), CALLS_MAX_LIMIT);
    let entries: Vec<serde_json::Value> = p
        .recent(limit)
        .into_iter()
        .map(|c| {
            serde_json::json!({
                "number": c.number,
                "name": c.name,
                "type": c.call_type,
                "timestamp_ms": c.timestamp_ms,
                "time": utc_text(c.timestamp_ms),
                "duration_s": c.duration_s,
            })
        })
        .collect();
    Ok(serde_json::Value::Array(entries))
}

/// Longest SMS body accepted: 10 concatenated GSM-7 segments.
const SMS_MAX_CHARS: usize = 1530;

/// A dialable number: digits with an optional leading `+`; spaces, dashes and
/// parentheses are dropped. Anything else (USSD `*#`, letters) is refused so
/// a caller cannot smuggle service codes through `dial`.
fn phone_number_param(p: &serde_json::Value, key: &str) -> Result<String, String> {
    let raw = str_param(p, key);
    let cleaned: String = raw
        .chars()
        .filter(|c| !matches!(c, ' ' | '-' | '(' | ')'))
        .collect();
    let digits = cleaned.strip_prefix('+').unwrap_or(&cleaned);
    if digits.len() < 3 || digits.len() > 15 || !digits.chars().all(|c| c.is_ascii_digit()) {
        return Err(format!(
            r#"requires {{"{key}": "<phone number>"}}, got `{raw}`"#
        ));
    }
    Ok(cleaned)
}

fn confirmed(
    result: crate::ffi::ConfirmedActionResult,
    ok: serde_json::Value,
) -> Result<serde_json::Value, String> {
    match result {
        crate::ffi::ConfirmedActionResult::Done => Ok(ok),
        crate::ffi::ConfirmedActionResult::Declined { reason } => {
            Err(format!("declined on the device: {reason}"))
        }
        crate::ffi::ConfirmedActionResult::Failed { reason } => Err(reason),
    }
}

// ---------------------------------------------------------------- calendar

pub fn calendar(agent: &Agent, req: &ActionRequest) -> Result<serde_json::Value, String> {
    let Some(p) = agent.calendar_provider() else {
        return Err("calendar provider not registered".into());
    };
    match req.action.as_str() {
        "upcoming" | "" => {
            let p_params = params(req);
            let days = clamp_limit(u64_param(&p_params, "days"), CALENDAR_MAX_DAYS_AHEAD);
            let limit = clamp_limit(u64_param(&p_params, "limit"), CALENDAR_MAX_LIMIT);
            let events: Vec<serde_json::Value> = p
                .upcoming(days.max(1), limit)
                .into_iter()
                .map(|e| {
                    serde_json::json!({
                        "title": e.title,
                        "description": e.description,
                        "location": e.location,
                        "start_ms": e.start_ms,
                        "end_ms": e.end_ms,
                        "start": utc_text(e.start_ms),
                        "end": utc_text(e.end_ms),
                        "calendar": e.calendar_name,
                    })
                })
                .collect();
            Ok(serde_json::Value::Array(events))
        }
        "add" => {
            let p_params = params(req);
            let title = str_param(&p_params, "title");
            if title.is_empty() {
                return Err(r#"calendar add requires {"title": "..."}"#.into());
            }
            let start = time_param(&p_params, "start")?;
            // A missing start used to become 0 — an event on 1 Jan 1970.
            if start <= 0 {
                return Err(
                    r#"calendar add requires {"start_ms": <epoch ms>} or {"start": "2026-12-31T18:00:00+05:00"}"#
                        .into(),
                );
            }
            let end = time_param(&p_params, "end")?;
            if end > 0 && end < start {
                return Err("event end is before its start".into());
            }
            match p.add_event(
                title,
                str_param(&p_params, "description"),
                str_param(&p_params, "location"),
                start,
                if end > 0 { end } else { start },
            ) {
                crate::ffi::CalendarWriteResult::Added { event_id } => {
                    Ok(serde_json::json!({ "ok": true, "event_id": event_id }))
                }
                crate::ffi::CalendarWriteResult::Failed { reason } => Err(reason),
            }
        }
        other => Err(format!("unknown calendar action `{other}`")),
    }
}

/// `{key}_ms`, or `{key}` as RFC 3339: a model gets a written time right far more
/// often than a number of milliseconds. 0 when neither is given.
fn time_param(p: &serde_json::Value, key: &str) -> Result<i64, String> {
    match p.get(key).and_then(|v| v.as_str()) {
        Some(text) if !text.trim().is_empty() => rfc3339_ms(text.trim()).ok_or_else(|| {
            format!(r#""{key}" must look like 2026-12-31T18:00:00+05:00, got `{text}`"#)
        }),
        _ => Ok(i64_param(p, &format!("{key}_ms"))),
    }
}

/// `2026-12-31T18:00[:00[.123]](Z|+05:00)`; the offset is required, a guess would be wrong.
fn rfc3339_ms(text: &str) -> Option<i64> {
    if !text.is_ascii() || text.len() < 17 {
        return None;
    }
    let (date, rest) = text.split_at(10);
    let clock = rest.strip_prefix(['T', 't', ' '])?;
    let at = clock.find(['Z', 'z', '+', '-'])?;
    let (clock, zone) = clock.split_at(at);
    let numbers = |s: &str, by: char| -> Option<Vec<i64>> {
        s.split(by)
            .map(|n| {
                let digits = !n.is_empty() && n.len() <= 4 && n.bytes().all(|b| b.is_ascii_digit());
                digits.then(|| n.parse().ok()).flatten()
            })
            .collect()
    };
    let &[year, month, day] = numbers(date, '-')?.as_slice() else {
        return None;
    };
    let whole = clock.split('.').next()?;
    let (hour, minute, second) = match *numbers(whole, ':')?.as_slice() {
        [h, m] => (h, m, 0),
        [h, m, s] => (h, m, s),
        _ => return None,
    };
    let offset = match zone {
        "Z" | "z" => 0,
        _ => {
            let &[h, m] = numbers(&zone[1..], ':')?.as_slice() else {
                return None;
            };
            let minutes = (h <= 14 && m < 60).then_some(h * 60 + m)?;
            if zone.starts_with('-') {
                -minutes
            } else {
                minutes
            }
        }
    };
    let leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0;
    let last_day = match month {
        2 => 28 + i64::from(leap),
        4 | 6 | 9 | 11 => 30,
        1..=12 => 31,
        _ => return None,
    };
    if !(1..=last_day).contains(&day) || hour > 23 || minute > 59 || second > 60 {
        return None;
    }
    // days from civil (Howard Hinnant)
    let y = if month <= 2 { year - 1 } else { year };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let doy = (153 * ((month + 9) % 12) + 2) / 5 + day - 1;
    let days = era * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468;
    Some((days * 86_400 + hour * 3600 + (minute - offset) * 60 + second) * 1000)
}

/// `2026-12-31T13:00:00Z`; the numbers stay next to it for programs.
fn utc_text(ms: i64) -> String {
    let secs = ms.div_euclid(1000);
    let (days, rest) = (secs.div_euclid(86_400), secs.rem_euclid(86_400));
    // civil from days (Howard Hinnant)
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let (day, month) = (
        doy - (153 * mp + 2) / 5 + 1,
        if mp < 10 { mp + 3 } else { mp - 9 },
    );
    let year = yoe + era * 400 + i64::from(month <= 2);
    format!(
        "{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}Z",
        rest / 3600,
        rest / 60 % 60,
        rest % 60
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ffi::{
        AppEntry, BluetoothStatus, CalendarWriteResult, CallLogEntry, DeviceInfo,
        PairedBluetoothDevice, SmsMessage, WifiNetwork, WifiStatus,
    };
    use crate::protocol::is_kernel_routed;
    use std::sync::Mutex;
    use vynkor_wire::proto::vynkor::envelope;

    fn agent_with(register: impl FnOnce(&crate::agent::Agent)) -> crate::agent::Agent {
        let agent = crate::agent::Agent::new(crate::ffi::AgentConfig {
            host_url: "ws://127.0.0.1:9".into(),
            jwt_token: String::new(),
            device_secret: String::new(),
            cert_pem: String::new(),
            device_id: "test-device".into(),
            capabilities: Vec::new(),
            os_version: "14".into(),
            arch: "x86_64".into(),
            user_id: "default".into(),
        });
        register(&agent);
        agent
    }

    fn request(cap_action: &str, params: serde_json::Value) -> ActionRequest {
        ActionRequest {
            action_id: "act-test".into(),
            action: cap_action.into(),
            params_json: serde_json::to_vec(&params).unwrap_or_default(),
            timeout_ms: 1000,
            streaming: false,
            caller_plugin_id: String::new(),
            target_plugin: String::new(),
        }
    }

    fn dispatch(agent: &crate::agent::Agent, cap: &str, req: ActionRequest) -> (i32, String) {
        let env = super::super::handle_action_request(agent, cap, req);
        match env.payload {
            Some(envelope::Payload::ActionResponse(r)) => {
                let data = if r.data_json.is_empty() {
                    String::new()
                } else {
                    String::from_utf8_lossy(&r.data_json).into_owned()
                };
                (r.status, if r.error.is_empty() { data } else { r.error })
            }
            other => panic!("expected ActionResponse, got {other:?}"),
        }
    }

    const OK: i32 = vynkor_wire::proto::vynkor::ActionStatus::ActionOk as i32;
    const ERR: i32 = vynkor_wire::proto::vynkor::ActionStatus::ActionError as i32;

    #[test]
    fn clamp_limit_zero_and_over_ceiling_resolve_to_max() {
        assert_eq!(clamp_limit(0, 100), 100);
        assert_eq!(clamp_limit(500, 100), 100);
        assert_eq!(clamp_limit(42, 100), 42);
        assert_eq!(clamp_limit(u64::MAX, 50), 50);
    }

    #[test]
    fn missing_provider_is_a_typed_error_not_a_panic() {
        let agent = agent_with(|_| {});
        for cap in [
            "device",
            "wifi",
            "bluetooth",
            "dnd",
            "ringer",
            "brightness",
            "flashlight",
            "launcher",
            "sms",
            "calls",
            "calendar",
        ] {
            let (status, msg) = dispatch(&agent, cap, request("", serde_json::json!({})));
            assert_eq!(status, ERR, "cap `{cap}`");
            assert!(msg.contains("not registered"), "cap `{cap}`: {msg}");
        }
    }

    #[test]
    fn unknown_capability_is_rejected() {
        let agent = agent_with(|_| {});
        let (status, msg) = dispatch(&agent, "teleport", request("go", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("unknown capability"));
    }

    // ------------------------------------------------------------ fakes

    struct FakeInfo;
    impl crate::ffi::DeviceInfoProvider for FakeInfo {
        fn snapshot(&self) -> DeviceInfo {
            DeviceInfo {
                model: "MI 6".into(),
                manufacturer: "Xiaomi".into(),
                brand: "xiaomi".into(),
                android_release: "14".into(),
                sdk_int: 34,
                locale: "ru-RU".into(),
                time_zone: "Asia/Tashkent".into(),
                screen_width_px: 1080,
                screen_height_px: 1920,
            }
        }
    }

    struct FakeWifi {
        scan_calls: Mutex<usize>,
    }
    impl FakeWifi {
        fn new() -> Self {
            Self {
                scan_calls: Mutex::new(0),
            }
        }
    }
    impl crate::ffi::WifiProvider for FakeWifi {
        fn status(&self) -> Option<WifiStatus> {
            Some(WifiStatus {
                enabled: true,
                ssid: "Home".into(),
                ip: "192.168.1.2".into(),
                link_speed_mbps: 866,
            })
        }
        fn scan(&self) -> Vec<WifiNetwork> {
            *self.scan_calls.lock().unwrap() += 1;
            (0..60)
                .map(|i| WifiNetwork {
                    ssid: format!("net-{i}"),
                    bssid: format!("00:00:00:00:{i:02}:00"),
                    rssi: -40 - i,
                    secure: true,
                })
                .collect()
        }
    }

    struct FakeBt;
    impl crate::ffi::BluetoothProvider for FakeBt {
        fn status(&self) -> Option<BluetoothStatus> {
            Some(BluetoothStatus {
                enabled: true,
                adapter_name: "phone".into(),
            })
        }
        fn paired(&self) -> Vec<PairedBluetoothDevice> {
            vec![PairedBluetoothDevice {
                name: "JBL".into(),
                address: "AA:BB".into(),
                connected: true,
            }]
        }
    }

    struct FakeDnd {
        set_to: Mutex<Option<String>>,
    }
    impl crate::ffi::DndProvider for FakeDnd {
        fn filter(&self) -> String {
            self.set_to
                .lock()
                .unwrap()
                .clone()
                .unwrap_or_else(|| "off".into())
        }
        fn set_filter(&self, mode: String) -> bool {
            *self.set_to.lock().unwrap() = Some(mode);
            true
        }
    }

    struct RefusingDnd;
    impl crate::ffi::DndProvider for RefusingDnd {
        fn filter(&self) -> String {
            "off".into()
        }
        fn set_filter(&self, _mode: String) -> bool {
            false
        }
    }

    struct FakeRinger {
        current: Mutex<String>,
    }
    impl crate::ffi::RingerProvider for FakeRinger {
        fn mode(&self) -> String {
            self.current.lock().unwrap().clone()
        }
        fn set_mode(&self, mode: String) -> bool {
            matches!(mode.as_str(), "normal" | "silent" | "vibrate")
                .then(|| *self.current.lock().unwrap() = mode)
                .is_some()
        }
    }

    struct FakeBrightness {
        level: Mutex<u8>,
        auto: Mutex<bool>,
    }
    impl crate::ffi::BrightnessProvider for FakeBrightness {
        fn level(&self) -> Option<u8> {
            Some(*self.level.lock().unwrap())
        }
        fn auto(&self) -> bool {
            *self.auto.lock().unwrap()
        }
        fn set_level(&self, level: u8) -> bool {
            *self.level.lock().unwrap() = level;
            true
        }
        fn set_auto(&self, on: bool) -> bool {
            *self.auto.lock().unwrap() = on;
            true
        }
    }

    struct FakeTorch {
        on: Mutex<bool>,
    }
    impl crate::ffi::FlashlightProvider for FakeTorch {
        fn available(&self) -> bool {
            true
        }
        fn is_on(&self) -> bool {
            *self.on.lock().unwrap()
        }
        fn set_on(&self, on: bool) -> bool {
            *self.on.lock().unwrap() = on;
            true
        }
    }

    struct NoFlash;
    impl crate::ffi::FlashlightProvider for NoFlash {
        fn available(&self) -> bool {
            false
        }
        fn is_on(&self) -> bool {
            false
        }
        fn set_on(&self, _on: bool) -> bool {
            false
        }
    }

    struct FakeLauncher {
        last_opened: Mutex<Option<String>>,
    }
    impl crate::ffi::LauncherProvider for FakeLauncher {
        fn apps(&self) -> Vec<AppEntry> {
            (0..300)
                .map(|i| AppEntry {
                    package_name: format!("app.{i}"),
                    app_name: format!("App {i}"),
                })
                .collect()
        }
        fn launch(&self, package_name: String) -> bool {
            *self.last_opened.lock().unwrap() = Some(package_name);
            true
        }
    }

    struct FakeSms;
    impl crate::ffi::SmsProvider for FakeSms {
        fn inbox(&self, query: String, limit: u32) -> Vec<SmsMessage> {
            (0..limit.min(5))
                .filter(|i| query.is_empty() || format!("body-{i}").contains(&query))
                .map(|i| SmsMessage {
                    sender: format!("+700{i}"),
                    body: format!("body-{i}"),
                    timestamp_ms: 1_000 + i as i64,
                })
                .collect()
        }
        fn send(&self, _to: String, _text: String) -> crate::ffi::ConfirmedActionResult {
            crate::ffi::ConfirmedActionResult::Done
        }
    }

    struct FakeCalls;
    impl crate::ffi::CallsProvider for FakeCalls {
        fn recent(&self, limit: u32) -> Vec<CallLogEntry> {
            (0..limit.min(3))
                .map(|i| CallLogEntry {
                    number: "+79160000000".into(),
                    name: format!("Caller {i}"),
                    call_type: "incoming".into(),
                    timestamp_ms: 2_000 + i as i64,
                    duration_s: 30,
                })
                .collect()
        }
        fn dial(&self, _number: String) -> crate::ffi::ConfirmedActionResult {
            crate::ffi::ConfirmedActionResult::Declined {
                reason: "denied".into(),
            }
        }
    }

    struct FakeCalendar {
        added: Mutex<Vec<String>>,
    }
    impl crate::ffi::CalendarProvider for FakeCalendar {
        fn upcoming(&self, _days: u32, limit: u32) -> Vec<crate::ffi::CalendarEvent> {
            (0..limit.min(2))
                .map(|i| crate::ffi::CalendarEvent {
                    title: format!("Event {i}"),
                    description: String::new(),
                    location: String::new(),
                    start_ms: 10_000 + i as i64,
                    end_ms: 11_000 + i as i64,
                    calendar_name: "Personal".into(),
                })
                .collect()
        }
        fn add_event(
            &self,
            title: String,
            _description: String,
            _location: String,
            _start_ms: i64,
            _end_ms: i64,
        ) -> CalendarWriteResult {
            self.added.lock().unwrap().push(title);
            CalendarWriteResult::Added { event_id: 77 }
        }
    }

    // ---------------------------------------------------------- tests

    #[test]
    fn written_times_are_understood() {
        let ms = 1_798_722_000_000;
        for ok in [
            "2026-12-31T18:00:00+05:00",
            "2026-12-31T18:00+05:00",
            "2026-12-31 13:00:00.250Z",
            "2026-12-31T08:30:00-04:30",
        ] {
            assert_eq!(rfc3339_ms(ok), Some(ms), "{ok}");
        }
        assert_eq!(utc_text(ms), "2026-12-31T13:00:00Z");
        assert_eq!(
            rfc3339_ms("2028-02-29T00:00:00Z").map(utc_text).unwrap(),
            "2028-02-29T00:00:00Z"
        );
        for bad in [
            "2026-12-31T18:00:00",
            "2026-02-30T18:00:00Z",
            "2026-13-01T18:00:00Z",
            "2026-12-31T25:00:00Z",
            "2026-12-31T18:00:00+5",
            "tomorrow at six pm Z",
            "2026-12-31T18:00:00+пять",
        ] {
            assert_eq!(rfc3339_ms(bad), None, "{bad}");
        }
        assert!(time_param(&serde_json::json!({"start": "soon"}), "start").is_err());
        assert_eq!(
            time_param(&serde_json::json!({"start_ms": 7}), "start"),
            Ok(7)
        );
    }

    #[test]
    fn the_chat_on_the_phone_runs_abilities_without_a_host() {
        let agent = agent_with(|a| a.set_device_info(std::sync::Arc::new(FakeInfo)));
        let r = agent.run_local("device".into(), b"{}".to_vec());
        assert!(matches!(r.status, crate::ffi::ActionReplyStatus::Ok));
        assert!(String::from_utf8(r.data_json).unwrap().contains("MI 6"));

        let agent = agent_with(|a| a.set_dnd(std::sync::Arc::new(RefusingDnd)));
        let r = agent.run_local("dnd".into(), br#"{"action":"set","mode":"all"}"#.to_vec());
        assert!(matches!(r.status, crate::ffi::ActionReplyStatus::Error));
        assert!(r.error.contains("failed to set dnd filter"), "{}", r.error);
        let r = agent.run_local("nope".into(), Vec::new());
        assert!(r.error.contains("unknown capability"), "{}", r.error);
    }

    #[test]
    fn device_info_roundtrips_all_fields() {
        let agent = agent_with(|a| a.set_device_info(std::sync::Arc::new(FakeInfo)));
        let (status, body) = dispatch(&agent, "device", request("", serde_json::json!({})));
        assert_eq!(status, OK);
        let v: serde_json::Value = serde_json::from_str(&body).unwrap();
        assert_eq!(v["model"], "MI 6");
        assert_eq!(v["sdk_int"], 34);
        assert_eq!(v["time_zone"], "Asia/Tashkent");
        assert_eq!(v["screen_width_px"], 1080);
    }

    #[test]
    fn wifi_scan_is_capped_at_ceiling() {
        let wifi = std::sync::Arc::new(FakeWifi::new());
        let arc_for_check = std::sync::Arc::clone(&wifi);
        let agent = agent_with(|a| a.set_wifi(wifi));
        let (status, body) = dispatch(&agent, "wifi", request("scan", serde_json::json!({})));
        assert_eq!(status, OK);
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(arr.len(), WIFI_SCAN_MAX_LIMIT as usize);
        assert!(*arc_for_check.scan_calls.lock().unwrap() == 1);
    }

    #[test]
    fn wifi_status_defaults_when_no_fix() {
        struct NoneWifi;
        impl crate::ffi::WifiProvider for NoneWifi {
            fn status(&self) -> Option<WifiStatus> {
                None
            }
            fn scan(&self) -> Vec<WifiNetwork> {
                vec![]
            }
        }
        let agent = agent_with(|a| a.set_wifi(std::sync::Arc::new(NoneWifi)));
        let (status, body) = dispatch(&agent, "wifi", request("status", serde_json::json!({})));
        assert_eq!(status, OK);
        assert_eq!(body, r#"{"enabled":false}"#);
    }

    #[test]
    fn unknown_wifi_action_is_typed_error() {
        let agent = agent_with(|a| a.set_wifi(std::sync::Arc::new(FakeWifi::new())));
        let (status, msg) = dispatch(&agent, "wifi", request("explode", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("unknown wifi action"));
    }

    #[test]
    fn bluetooth_status_and_paired() {
        let agent = agent_with(|a| a.set_bluetooth(std::sync::Arc::new(FakeBt)));
        let (_, body) = dispatch(
            &agent,
            "bluetooth",
            request("status", serde_json::json!({})),
        );
        assert!(body.contains("\"adapter_name\":\"phone\""));
        let (_, body) = dispatch(
            &agent,
            "bluetooth",
            request("paired", serde_json::json!({})),
        );
        assert!(body.contains("JBL"));
    }

    #[test]
    fn dnd_set_updates_filter_and_requires_mode() {
        let dnd = std::sync::Arc::new(FakeDnd {
            set_to: Mutex::new(None),
        });
        let agent = agent_with(|a| a.set_dnd(dnd));
        let (status, _) = dispatch(
            &agent,
            "dnd",
            request("set", serde_json::json!({ "mode": "priority" })),
        );
        assert_eq!(status, OK);
        let (_, body) = dispatch(&agent, "dnd", request("get", serde_json::json!({})));
        assert_eq!(body, r#"{"filter":"priority"}"#);

        let (status, msg) = dispatch(&agent, "dnd", request("set", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("requires"));
    }

    #[test]
    fn dnd_refusal_surfaces_as_error() {
        let agent = agent_with(|a| a.set_dnd(std::sync::Arc::new(RefusingDnd)));
        let (status, msg) = dispatch(
            &agent,
            "dnd",
            request("set", serde_json::json!({ "mode": "none" })),
        );
        assert_eq!(status, ERR);
        assert!(msg.contains("policy access"));
    }

    #[test]
    fn ringer_rejects_invalid_mode() {
        let agent = agent_with(|a| {
            a.set_ringer(std::sync::Arc::new(FakeRinger {
                current: Mutex::new("normal".into()),
            }))
        });
        let (status, _) = dispatch(
            &agent,
            "ringer",
            request("set", serde_json::json!({ "mode": "loud" })),
        );
        assert_eq!(status, ERR, "invalid mode must not silently succeed");
        let (status, body) = dispatch(
            &agent,
            "ringer",
            request("set", serde_json::json!({ "mode": "vibrate" })),
        );
        assert_eq!(status, OK);
        assert_eq!(body, r#"{"mode":"vibrate"}"#);
    }

    #[test]
    fn brightness_set_validates_range_and_updates_state() {
        let agent = agent_with(|a| {
            a.set_brightness(std::sync::Arc::new(FakeBrightness {
                level: Mutex::new(120),
                auto: Mutex::new(false),
            }))
        });
        let (status, msg) = dispatch(
            &agent,
            "brightness",
            request("set", serde_json::json!({ "level": 999 })),
        );
        assert_eq!(status, ERR);
        assert!(msg.contains("0..=255"));

        let (status, body) = dispatch(
            &agent,
            "brightness",
            request("set", serde_json::json!({ "level": 42, "auto": true })),
        );
        assert_eq!(status, OK);
        assert_eq!(body, r#"{"auto":true,"level":42}"#);

        let (status, msg) = dispatch(&agent, "brightness", request("set", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("requires"));
    }

    #[test]
    fn flashlight_toggle_flips_state() {
        let agent = agent_with(|a| {
            a.set_flashlight(std::sync::Arc::new(FakeTorch {
                on: Mutex::new(false),
            }))
        });
        let (status, body) = dispatch(
            &agent,
            "flashlight",
            request("toggle", serde_json::json!({})),
        );
        assert_eq!(status, OK);
        assert_eq!(body, r#"{"on":true}"#);
        let (_, body) = dispatch(&agent, "flashlight", request("get", serde_json::json!({})));
        assert_eq!(body, r#"{"available":true,"on":true}"#);
    }

    #[test]
    fn flashlight_absent_unit_refuses_mutations_but_answers_get() {
        let agent = agent_with(|a| a.set_flashlight(std::sync::Arc::new(NoFlash)));
        let (status, msg) = dispatch(&agent, "flashlight", request("on", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("no flash unit"));
        let (status, body) = dispatch(&agent, "flashlight", request("get", serde_json::json!({})));
        assert_eq!(status, OK);
        assert_eq!(body, r#"{"available":false,"on":false}"#);
    }

    #[test]
    fn launcher_list_is_capped_and_open_needs_package() {
        let launcher = std::sync::Arc::new(FakeLauncher {
            last_opened: Mutex::new(None),
        });
        let provider: std::sync::Arc<dyn crate::ffi::LauncherProvider> = launcher.clone();
        let agent = agent_with(|a| a.set_launcher(provider));

        let (status, body) = dispatch(
            &agent,
            "launcher",
            request("list", serde_json::json!({ "limit": 5000 })),
        );
        assert_eq!(status, OK);
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(arr.len(), LAUNCHER_MAX_LIMIT as usize);

        let (status, msg) = dispatch(&agent, "launcher", request("open", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("requires"));

        let (status, body) = dispatch(
            &agent,
            "launcher",
            request("open", serde_json::json!({ "package": "com.whatsapp" })),
        );
        assert_eq!(status, OK);
        assert_eq!(
            launcher.last_opened.lock().unwrap().as_deref(),
            Some("com.whatsapp")
        );
        assert_eq!(body, r#"{"ok":true}"#);
    }

    #[test]
    fn sms_inbox_clamps_limit_and_applies_query() {
        let agent = agent_with(|a| a.set_sms(std::sync::Arc::new(FakeSms)));
        let (status, body) = dispatch(
            &agent,
            "sms",
            request("inbox", serde_json::json!({ "query": "body-1" })),
        );
        assert_eq!(status, OK);
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(arr.len(), 1);
        assert_eq!(arr[0]["sender"], "+7001");

        let (_, body) = dispatch(&agent, "sms", request("inbox", serde_json::json!({})));
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(
            arr.len(),
            5,
            "fake provider only has 5 rows; limit clamped to ceiling"
        );
    }

    #[test]
    fn calls_recent_clamps_limit() {
        let agent = agent_with(|a| a.set_calls(std::sync::Arc::new(FakeCalls)));
        let (_, body) = dispatch(
            &agent,
            "calls",
            request("recent", serde_json::json!({ "limit": 99 })),
        );
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(arr.len(), 3);
        assert_eq!(arr[0]["type"], "incoming");
    }

    /// Records what reached the provider; answers with a fixed outcome.
    struct RecordingSms {
        sent: Mutex<Vec<(String, String)>>,
    }
    impl crate::ffi::SmsProvider for RecordingSms {
        fn inbox(&self, _query: String, _limit: u32) -> Vec<SmsMessage> {
            Vec::new()
        }
        fn send(&self, to: String, text: String) -> crate::ffi::ConfirmedActionResult {
            self.sent.lock().unwrap().push((to, text));
            crate::ffi::ConfirmedActionResult::Done
        }
    }

    #[test]
    fn sms_send_validates_and_normalises_before_the_provider() {
        let fake = std::sync::Arc::new(RecordingSms {
            sent: Mutex::new(Vec::new()),
        });
        let f = fake.clone();
        let agent = agent_with(move |a| a.set_sms(f));

        let (status, body) = dispatch(
            &agent,
            "sms",
            request(
                "send",
                serde_json::json!({ "to": "+998 (90) 174-11-45", "text": "hi" }),
            ),
        );
        assert_eq!(status, OK, "{body}");
        assert_eq!(fake.sent.lock().unwrap()[0].0, "+998901741145");

        // USSD / letters / empty text never reach the provider.
        for bad in [
            serde_json::json!({ "to": "*100#", "text": "x" }),
            serde_json::json!({ "to": "abc", "text": "x" }),
            serde_json::json!({ "to": "+998901741145", "text": "  " }),
            serde_json::json!({ "to": "+998901741145", "text": "x".repeat(SMS_MAX_CHARS + 1) }),
        ] {
            let (status, _) = dispatch(&agent, "sms", request("send", bad));
            assert_eq!(status, ERR);
        }
        assert_eq!(fake.sent.lock().unwrap().len(), 1);
    }

    #[test]
    fn calls_dial_denied_on_device_is_an_error() {
        let agent = agent_with(|a| a.set_calls(std::sync::Arc::new(FakeCalls)));
        let (status, body) = dispatch(
            &agent,
            "calls",
            request("dial", serde_json::json!({ "number": "+998901741145" })),
        );
        assert_eq!(status, ERR);
        assert!(body.contains("declined on the device"), "{body}");

        let (status, _) = dispatch(&agent, "calls", request("dial", serde_json::json!({})));
        assert_eq!(status, ERR);
    }

    #[test]
    fn calendar_upcoming_and_add_roundtrip() {
        let fake = std::sync::Arc::new(FakeCalendar {
            added: Mutex::new(Vec::new()),
        });
        let cal: std::sync::Arc<dyn crate::ffi::CalendarProvider> = fake.clone();
        let agent = agent_with(|a| a.set_calendar(cal));

        let (status, body) = dispatch(
            &agent,
            "calendar",
            request("upcoming", serde_json::json!({})),
        );
        assert_eq!(status, OK);
        let arr: Vec<serde_json::Value> = serde_json::from_str(&body).unwrap();
        assert_eq!(arr.len(), 2);
        assert_eq!(arr[0]["calendar"], "Personal");

        let (status, body) = dispatch(
            &agent,
            "calendar",
            request(
                "add",
                serde_json::json!({
                    "title": "Standup",
                    "start_ms": 123,
                    "end_ms": 456,
                    "description": "daily",
                    "location": "office"
                }),
            ),
        );
        assert_eq!(status, OK);
        assert!(body.contains(r#""event_id":77"#));
        assert_eq!(*fake.added.lock().unwrap(), vec!["Standup".to_string()]);
    }

    #[test]
    fn calendar_add_validates_title_and_time_order() {
        let agent = agent_with(|a| {
            a.set_calendar(std::sync::Arc::new(FakeCalendar {
                added: Mutex::new(Vec::new()),
            }))
        });
        let (status, msg) = dispatch(&agent, "calendar", request("add", serde_json::json!({})));
        assert_eq!(status, ERR);
        assert!(msg.contains("title"));

        let (status, msg) = dispatch(
            &agent,
            "calendar",
            request(
                "add",
                serde_json::json!({ "title": "x", "start_ms": 200, "end_ms": 100 }),
            ),
        );
        assert_eq!(status, ERR);
        assert!(msg.contains("before its start"));
    }

    #[test]
    fn responses_are_kernel_routed_envelopes() {
        use prost::Message as _;
        let agent = agent_with(|a| {
            a.set_ringer(std::sync::Arc::new(FakeRinger {
                current: Mutex::new("normal".into()),
            }))
        });
        let env = super::super::handle_action_request(
            &agent,
            "ringer",
            request("get", serde_json::json!({})),
        );
        assert!(matches!(
            env.payload,
            Some(envelope::Payload::ActionResponse(_))
        ));
        let mut payload = Vec::new();
        env.encode(&mut payload).unwrap();
        let frame = crate::protocol::build_frame("kernel", 0, payload);
        assert!(is_kernel_routed(&frame));
    }
}
