package com.jigin.tvremote.tv

/**
 * Shared constants. Keep these identical in the phone app.
 *
 * Discovery : TV broadcasts a UDP packet every 2s to 255.255.255.255:BEACON_PORT
 *             {"app":"tvremote","name":"<tv name>","port":<bound COMMAND_PORT>}
 * Commands  : phone opens TCP to <tv ip>:port from the beacon.
 *             On connect the TV sends "TVREMOTE 1", then one line per command:
 *             PING             -> PONG
 *             OPEN <package>   -> OK | ERR <reason>
 *             MOVE <dx> <dy>   -> (no reply; TV may edge-scroll when pinned)
 *             SCROLL <dx> <dy> -> (no reply; old "SCROLL <dy>" still accepted as dx=0)
 *             DPAD UP|DOWN|LEFT|RIGHT|CENTER -> OK | ERR <reason>
 *             CLICK / LONGPRESS / BACK / RECENTS -> OK | ERR <reason>
 *             HOME             -> bring LauncherActivity to front; OK | ERR
 *             LIST_FAVORITES   -> FAVORITES <pkg,pkg,...>
 *             PIN <package>    -> OK | ERR <reason>
 *             UNPIN <package>  -> OK | ERR <reason>
 */
object Protocol {
    const val APP_ID = "tvremote"
    const val BEACON_PORT = 9999
    const val COMMAND_PORT = 48231
    const val BEACON_INTERVAL_MS = 2000L
    const val HANDSHAKE = "TVREMOTE 1"
}
