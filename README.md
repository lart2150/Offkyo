# Offkyo

An Android remote for older network AV receivers that speak the **eISCP** control protocol.

Most remote apps for these receivers focus on streaming. Offkyo focuses on **controlling
the receiver itself**: power, volume, inputs, listening modes, tone and speaker levels,
plus remotes for the receiver's menus and for a Blu-ray player and TV over HDMI-CEC.

> **Not affiliated.** Offkyo is an independent hobby project. It is not made, endorsed or
> supported by the receiver manufacturer. Brand and model names are used only to say which
> hardware it works with, and belong to their owners.

## Features

- **Finds the receiver** on your Wi-Fi automatically, or you can enter its IP address.
- **Power, volume and mute.** Hold the +/− buttons to repeat, or use the phone's own volume keys.
- **Inputs** come from the receiver's own capability list, with the names you gave them.
- **Listening modes as a list.** Pick a mode directly instead of cycling through
  Movie/Music/Game. Modes the receiver reports as unavailable for the current signal are
  crossed out.
- **Signal info:** the incoming format and the output, e.g.
  `In HDMI 1 · Dolby D+ · 48 kHz · 5.1 ch` and `Out Dolby D+ · 4.1 ch`.
- **Sound:** front bass and treble, center and subwoofer levels, Phase Matching Bass and
  Music Optimizer, all limited to the ranges the receiver reports.
- **Remotes:**
  - receiver on-screen menu (cursor, Home, Quick, Setup, Display, Dimmer)
  - Blu-ray/DVD player over HDMI-CEC
  - TV over HDMI-CEC
- **Live state.** Changes made with the front-panel knob, the IR remote or another app
  show up immediately.

## Compatibility

Offkyo talks to receivers over **eISCP on TCP port 60128**, the network control protocol
used by Onkyo network receivers and related brands.

It's **built for 2011–2015 network receivers**. Earlier and later eISCP models may work, with
some controls unavailable or limited:

| Model years | Expected | Notes |
|---|---|---|
| 2011–2015 | Works | Tested daily on a TX-NR525 (2013, North America). Other models from these years answer the same capability query and use the same command formats. |
| 2008–2010 | Partly | Most don't report their capabilities, so a generic set of inputs and controls is shown. Some 2008–09 units may not be found automatically; enter the IP address instead. |
| 2016 and later | Mostly | Center and subwoofer levels use a newer format that Offkyo doesn't support yet, so those two sliders won't work correctly. On models with 0.5 dB volume steps, the volume number is shown in raw half-steps. Everything else should work. |
| 2023 and later | Unknown | Untested. |

These are expectations based on the protocol, not test results. Only the TX-NR525 has
been tested.

For control while the receiver is in standby (including power-on), turn on
**Network Standby** in the receiver's setup menu.

If you try another model, please open an issue saying what worked.

## Requirements

- Android 13 (API 33) or newer
- The phone on the same network as the receiver

## Building

You need JDK 17+ and the Android SDK (platform 37.2 and build-tools). Android Studio
includes both.

```sh
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # unit tests
./gradlew createDebugUnitTestCoverageReport
                                 # app/build/reports/coverage/test/debug/
```

On Windows use `gradlew.bat`. Release builds (`assembleRelease`) are shrunk with R8 to about
2.5 MB. They're signed with the debug key until a release key is set up.

To install on a phone with USB debugging on:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## How it works

- One persistent TCP connection. Every message the receiver sends is treated as state, so
  echoes, query replies and unsolicited updates all go through the same path.
- Commands go out at least 100 ms apart. Slider values are coalesced so only the latest is
  sent, and volume steps are capped so a held button never builds a backlog.
- On connect, the app reads the receiver's capability profile (`NRIQSTN`). The inputs, ranges
  and available controls shown all come from it.
- The connection reconnects automatically. A watchdog notices when the receiver goes silent.

[`PROTOCOL.md`](PROTOCOL.md) documents the protocol in detail: framing, discovery, the
command reference and behavior verified on real hardware.

### Project layout

```
app/src/main/java/com/offkyo/remote/
  protocol/   framing, discovery, capability profile, command builder, listening modes
  data/       connection client, receiver state, saved receiver
  ui/         Compose screens: Connect, Home, Sound, Remote
app/src/test/
  testing/FakeReceiver.kt    a small fake eISCP receiver for client tests
  resources/captures/        byte-exact captures from a real receiver
```

## Tests

The unit tests run on the JVM, with no device needed. The connection client is tested
against `FakeReceiver`, a local eISCP server seeded with real captured traffic. It can echo
commands, push updates, go silent, drop the connection or send garbage. The framing and
parsing code is tested against the same captures, plus a fuzz test.

## Credits

- The command reference in `reference/eiscp-commands.yaml` comes from
  [onkyo-eiscp](https://github.com/miracle2k/onkyo-eiscp) (MIT, see
  `reference/eiscp-commands.LICENSE`).

## License

Copyright 2026 Brian Engert

Licensed under the [Apache License, Version 2.0](LICENSE). The bundled
`reference/eiscp-commands.yaml` keeps its own MIT license.
