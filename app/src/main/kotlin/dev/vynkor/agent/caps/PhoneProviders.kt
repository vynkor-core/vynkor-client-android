package dev.vynkor.agent.caps

import android.content.Context
import dev.vynkor.agent.Agent

/** Everything the phone can do, for a host that asks and for the chat on the phone itself. */
internal fun registerPhone(agent: Agent, context: Context) {
    agent.setBattery(BatteryProviderImpl(context))
    agent.setLocation(LocationProviderImpl(context))
    agent.setClipboard(ClipboardProviderImpl(context))
    agent.setContacts(ContactsProviderImpl(context))
    agent.setDeviceInfo(DeviceInfoProviderImpl(context))
    agent.setWifi(WifiProviderImpl(context))
    agent.setBluetooth(BluetoothProviderImpl(context))
    agent.setDnd(DndProviderImpl(context))
    agent.setRinger(RingerProviderImpl(context))
    agent.setBrightness(BrightnessProviderImpl(context))
    agent.setFlashlight(FlashlightProviderImpl(context))
    agent.setLauncher(LauncherProviderImpl(context))
    agent.setSms(SmsProviderImpl(context))
    agent.setCalls(CallsProviderImpl(context))
    agent.setCalendar(CalendarProviderImpl(context))
}
