# Onkyo eISCP Network Protocol: what the official remote app sends

Sources:
- `onkyo-eiscp` (github.com/miracle2k/onkyo-eiscp, MIT): Python reference implementation. Its command database is kept as `reference/eiscp-commands.yaml`, generated from Onkyo's `ISCP_AVR_134.xlsx`.
- The behavior of the official **Onkyo Remote 2.2.3** app (`com.onkyo.jp.onkyoremote`): which commands it sends, its pacing and polling.
- Live captures and probes of a TX-NR525 (§6).

---

## 1. Transport

| | |
|---|---|
| Port | **60128** (TCP for control, UDP for discovery). The ECN reply can name a different port; use that one. |
| Connection | One persistent TCP connection. The receiver pushes unsolicited status updates on it, for example when someone turns the physical volume knob. |
| Encoding | UTF-8 payload |

### 1.1 Packet framing (eISCP)

```
offset size  field
0      4     "ISCP"                    magic
4      4     header size  = 16         big-endian uint32
8      4     data size    = N          big-endian uint32
12     1     version      = 0x01
13     3     reserved     = 00 00 00
16     N     ISCP message
```

ISCP message (payload):

```
'!'  <unit-type char>  <3-char command> <parameter>  <terminator>
```

- **Unit type**: `'1'` = receiver. Discovery uses `'x'` (any). The official app copies the unit char from the receiver's ECN reply and reuses it for every command. It forces `'4'` for `CD-P800NT` and `C-N7050`.
- **Terminator sent by the official app: `\n` (LF)**. So `N = len(cmd+param) + 3`. The Python lib sends `\r` instead. Receivers accept CR, LF or CRLF.
- **Receiver → app**: the payload ends with `0x1A` (EOF), usually followed by `\r\n`. Strip all three. The app's discovery code also strips a trailing `0x19`.

Example: `PWR01` → `49 53 43 50 00 00 00 10 00 00 00 08 01 00 00 00 21 31 50 57 52 30 31 0A`

```kotlin
fun packet(msg: String, unit: Char = '1'): ByteArray {
    val body = "!$unit$msg\n".toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(16 + body.size)
        .put("ISCP".toByteArray()).putInt(16).putInt(body.size)
        .put(1).put(byteArrayOf(0, 0, 0)).put(body).array()
}
// Parse: read 16-byte header, verify "ISCP", read dataSize bytes,
// drop leading "!x", trim trailing 0x1A / \r / \n. cmd = s[0..3], param = s[3..]
```

Streams can split or merge packets. Always buffer and frame on the header's data size; the app does this with a 32 KB rolling buffer.

### 1.2 Send pacing and coalescing (official app behavior)

The official app:
- Every outgoing command goes into one FIFO queue.
- **After each write, the app waits 100 ms before sending the next packet.** The spec says a reply should arrive within 50 ms. The Python author measured 200–300 ms in practice.
- **Coalescing**: slider-type commands (absolute volume, tone, speaker levels) are queued with a key. When a new one is queued and two with the same key are already waiting, the older one is dropped. Dragging a volume slider therefore doesn't flood the receiver. Do the same in your app.
- Queries are `<CMD>QSTN` (for example `PWRQSTN`). The receiver answers with the current value. A *set* command also gets the new value echoed back, so **treat every inbound message as state** and don't pair requests with responses.

---

## 2. Discovery

1. Open a UDP socket and **broadcast** `ISCP`-framed `!xECNQSTN\n` to `255.255.255.255:60128`. The app repeats this on a timer.
   - The Python lib also sends `!pECNQSTN` for Pioneer units.
2. Each receiver replies by unicast UDP:

   ```
   !1ECN<model>/<port>/<area>/<identifier>
   e.g.  !1ECNTX-NR609/60128/DX/0009B0123456
   ```

   | field | meaning |
   |---|---|
   | `model` | e.g. `TX-NR609` |
   | `port` | TCP control port (normally 60128) |
   | `area` | `DX` = North America, `XX` = EU/Asia, `JJ` = Japan |
   | `identifier` | unique ID (MAC-based). Use it as the device key. |

3. A device drops out of the list if it hasn't answered for **35 s**.
4. In parallel, the app runs UPnP/SSDP. The UPnP device descriptor is at `http://<ip>:8888/upnp_descriptor_0`, which is also where the app gets the device icon. SSDP is only required for 2008/2009 models.

---

## 3. Connection sequence

```
DISCONNECTED → WAIT_CONNECT → WAIT_NRI → WAIT_INITIAL_ZONE_POWER → WAIT_INITIAL_ZONE_INFO → QUERY_COMPLETED → CONNECTED
```

1. **TCP connect** to `ip:port` from ECN.
2. **Get the capability profile**:
   - If `model + area` is in the bundled **known device list** (2008–2012 models, `assets/devicelist/<year>/<MODEL>_<AREA>.xml`, falling back from `XX` to `MX`), the app **loads the bundled XML and does not query the receiver**. These older units don't support `NRI` reliably.
   - Otherwise it sends **`NRIQSTN`**. The reply is `NRI<?xml …><response status="ok"><device …>…` (see §5).
3. **Zone power poll**: sends `PWRQSTN`, plus `ZPWQSTN` / `PW3QSTN` / `PW4QSTN` for each zone in the profile. Repeats every **2.5 s** until all zones answer.
4. **Zone info poll**, only for capabilities the profile enables:

   | Query | When |
   |---|---|
   | `AMTQSTN`, `MVLQSTN` (or zone equivalents) | zone has volume |
   | `ZBLQSTN` / `BL3QSTN` | zone has balance |
   | `TFRQSTN TFWQSTN TFHQSTN TCTQSTN TSRQSTN TSBQSTN TSWQSTN` | per tone control present (main). Zone2 `ZTN`, Zone3 `TN3` |
   | `CTLQSTN SWLQSTN SW2QSTN` | per speaker-level control present |
   | `SLIQSTN` (selector) | always |
   | `TUNQSTN PRSQSTN` | always (tuner freq + preset) |
   | `PMBQSTN DIRQSTN MOTQSTN` | Phase Matching Bass / Tone Direct / Music Optimizer present |
   | `LMDQSTN` | any listening-mode button present |
   | `IFAQSTN` | audio-info display |
   | `NSBQSTN` | network standby (sidebar) |
   | `CECQSTN` | HDMI-CEC status (CEC remote screens) |

5. **Power-off keep-alive**: when every zone is in standby, the app polls `PWRQSTN` every **1 s**. After 5 unanswered polls it drops the connection and reconnects. Turning a receiver on over the network needs **Network Standby** (`NSBON`). Without it the TCP port closes in standby.
6. The app disconnects when it goes to the background and reconnects on resume.

---

## 4. Command reference (what the app sends)

### 4.1 Zone mapping

The same function uses a different 3-letter command in each zone:

| Function | Main | Zone 2 | Zone 3 | Zone 4 |
|---|---|---|---|---|
| Power | `PWR` | `ZPW` | `PW3` | `PW4` |
| Mute | `AMT` | `ZMT` | `MT3` | `MT4` |
| Volume | `MVL` | `ZVL` | `VL3` | `VL4` |
| Input selector | `SLI` | `SLZ` | `SL3` | `SL4` |
| Balance | – | `ZBL` | `BL3` | – |
| Tuner freq | `TUN` | `TUZ` | `TU3` | `TU4` |
| Tuner preset | `PRS` | `PRZ` | `PR3` | `PR4` |
| NET/USB op (pre-2012 models) | `NTC` | `NTZ` | `NT3` | `NT4` |
| Tone | `TFR TFW TFH TCT TSR TSB TSW` | `ZTN` | `TN3` | – |
| Speaker level | `CTL SWL SW2` | – | – | – |

### 4.2 Power, volume, mute

| Action | Sent | Notes |
|---|---|---|
| Power on/off | `PWR01` / `PWR00` | After off, starts the §3.5 poll. |
| Power toggle (RI amp) | `CAPPWRTG` | see §4.10 |
| Mute on/off | `AMT01` / `AMT00` | Spec also allows `AMTTG`. |
| Volume step | `MVLUP` / `MVLDOWN` | on-screen +/- and **Android hardware volume keys** |
| Volume absolute | `MVL` + **2-digit uppercase hex** | e.g. 40 → `MVL28`. Coalesced. Range from profile `volmax` (often 80 or 100). Newer models have `volstep="0.5"`, so the hex value is 2× the dB number (0–200). |
| Reply | `MVL28`, `AMT01`, `PWR01` | |

### 4.3 Input selector

| Action | Sent |
|---|---|
| Select input | `SLI` + 2-digit hex selector ID, e.g. `SLI10` (BD/DVD), `SLI2B` (NET) |

Selector IDs the app knows (names vary by model and come from the profile):

```
00 VIDEO1 (VCR/DVR)   01 VIDEO2 (CBL/SAT)  02 VIDEO3 (GAME)   03 VIDEO4 (AUX)
04 VIDEO5             05 VIDEO6 (PC)       06 VIDEO7          07-09 EXTRA1-3
10 BD/DVD             11 STRM BOX          12 TV
20 TV/TAPE            21 TAPE2             22 PHONO           23 TV/CD
24 FM                 25 AM                26 TUNER           27 MUSIC SERVER
28 INTERNET RADIO     29 USB(front)        2A USB(rear)       2B NET
2C USB                2D AIRPLAY           2E BLUETOOTH       30 MULTICH
31 XM                 32 SIRIUS            33 DAB             40 UNIVERSAL PORT
41 LINE1              42 LINE2             44 OPTICAL         45 COAXIAL
80 SOURCE (zones only: follow main zone)
```

The spec also allows `SLIUP` / `SLIDOWN`.

### 4.4 Tone, speaker levels, listening mode, audio toggles (main zone)

| Action | Sent | Format |
|---|---|---|
| Bass / treble | `TFRB+4`, `TFRT-2`, `TFRB00` | `B` or `T` + signed **1-digit hex** (`-A`..`+A`), zero = `00`. Range and step come from profile `<control id="Bass" min max step>`. The reply has both values, e.g. `TFRB+4T-2`. |
| Zone 2/3 tone | `ZTNB+2`, `TN3T-4` | same format |
| Center / subwoofer level | `CTL+3`, `SWL-A`, `SWL00` | pre-2016 models: signed 1-digit hex. **2016+**: signed 2-digit hex with 0.5 dB steps (`SWL+06`, zero = `000`). |
| Listening mode buttons | `LMDMOVIE`, `LMDMUSIC`, `LMDGAME` | cycles within the group |
| | `LMD00` Stereo, `LMD01` Direct, `LMD04` THX, `LMD11` Pure Audio | shown only if the profile has `LMD Stereo` / `LMD Direct` / `LMD THX` / `LMD Pure Audio` |
| Phase Matching Bass | `PMB01` / `PMB00` | |
| Tone Direct | `DIR01` / `DIR00` | |
| Music Optimizer | `MOT01` / `MOT00` | |
| Audio info | `IFAQSTN` → `IFAHDMI1,PCM,48kHz,5.1ch,Stereo,5.1ch` | comma-separated: input, format, sample rate, input channels, listening mode, output channels |
| Video info | `IFVQSTN` → `IFVHDMI1,1920x1080 24Hz,RGB,24bit,Main,1920x1080 24Hz,RGB,24bit,` | |

The full `LMD` code table is in `eiscp-commands.yaml`.

### 4.5 Receiver remote (on-screen menu, display)

| Button | Sent |
|---|---|
| Up / Down / Left / Right / Enter / Exit | `OSDUP` `OSDDOWN` `OSDLEFT` `OSDRIGHT` `OSDENTER` `OSDEXIT` |
| Home | `OSDHOME` |
| Setup / Menu | `OSDMENU` |
| Quick setup | `OSDQUICK` |
| Display toggle | `DIFTG` |
| Dimmer cycle | `DIMDIM` |

### 4.6 Tuner (AM/FM)

| Action | Sent |
|---|---|
| Tune up/down | `TUNUP` / `TUNDOWN` |
| Preset up/down | `PRSUP` / `PRSDOWN` |
| Direct frequency | `TUN` + **5-digit decimal**. FM is in 10 kHz units (98.7 MHz → `TUN09870`). AM is in kHz (`TUN01010`). |
| Store current station to preset N | `PRM` + 2-digit hex (`PRM05`) |
| Recall preset N (spec, not used by the app UI) | `PRS` + 2-digit hex |
| Reply | `TUN09870`, `PRS05` |

Default ranges when the profile has none: FM 87.5–108 MHz (JP 76–90), AM 522/530–1710 kHz. Step comes from the profile `<tuner band="FM" step=…>`. Default FM step is 50 kHz (EU) or 100 kHz/200 kHz (US). AM step is 9 or 10 kHz.

2014+ models: preset names are fetched with `sPSCQSTNPS001`, `…002`, and so on.

DAB: `TUNUP`/`TUNDOWN` + `OSDENTER`, `PRSUP`/`PRSDOWN`, then `PRSQSTN` + `DSNQSTN` (station name). The app repolls every 5 s while DAB is selected.

### 4.7 HDMI-CEC control of other devices

| Target | Main zone | Zone 2 |
|---|---|---|
| TV | `CTV` | `CT2` |
| BD/DVD player | `CDV` | `CD2` |

Parameters sent by the app:
- **TV**: `POWER INPUT CHUP CHDN VLUP VLDN MUTE GUIDE SETUP DISP PREV CLEAR RETURN UP DOWN LEFT RIGHT ENTER 0-9 A-D` (A–D are color keys; the color mapping depends on region, see §7)
- **Player**: `POWER PLAY PAUSE STOP FF REW SKIP.F SKIP.R TOPMENU MENU SETUP DISP RETURN CLEAR UP DOWN LEFT RIGHT ENTER 0-9 A-D`

Related commands:
- `CEC01` / `CECQSTN`: enable HDMI-CEC. The app offers this when CEC is off.
- `CCMQSTN`: query which monitor CEC controls.
- The receiver does **not** reply to `CTV` / `CDV`. Don't wait for a reply.

### 4.8 CD (RI / built-in)

| Action | Sent |
|---|---|
| Transport | `CCDPLAY` `CCDPAUSE` `CCDSTOP` `CCDFF` `CCDREW` `CCDSKIP.F` `CCDSKIP.R` `CCDREPEAT` `CCDRANDOM` `CCDPOWER` |
| Number keys | `CCD0`…`CCD10` |
| Built-in CD (network CD receivers) | `CFS%03d` folder, `CTS%03d` track, `SCEmm:ss` seek. Status polls: `DSTQSTN CFSQSTN CTSQSTN CSTQSTN CTMQSTN` when TV/CD is selected. |

### 4.9 Network / USB (brief)

The official app is mainly a NET client too, so this part is large. The essentials:

- **Op key target**: for models **before 2012**, NET keys use the zone's own command (`NTC` / `NTZ` / `NT3` / `NT4`). For **2012+** they always use `NTC`. `MENU`, `TOP`, `MODE` and `LIST` always use `NTC`.
- Keys: `PLAY PAUSE STOP TRUP TRDN FF REW REPEAT RANDOM RETURN TOP MENU LIST DISPLAY UP DOWN LEFT RIGHT SELECT F1 F2` (F1/F2 = thumbs up/down)
- Select service: `NSV` + `%02X` + `0` (e.g. `NSV000` DLNA, `NSV0E0` TuneIn). IDs are listed in §7.
- Status queries the app issues: `NATQSTN` artist, `NALQSTN` album, `NTIQSTN` title, `NTMQSTN` time, `NTRQSTN` track, `NSTQSTN` play status, `NMSQSTN` menu status, `NJAREQ` album art, `NLTQSTN` list title.
- List browsing: 2011 and older use `NLSL<line>`. 2012+ use the XML list API: `NLAL<seq4><layer2><start4><count4>` to fetch and `NLAI<layer2><index4>----` to select.
- Seek: `NTSmm:ss` / `NTShh:mm:ss`. Keyboard input: `NKY<text>`. Popup replies: `POP…`, `NCP…`.
- Network standby: `NSBON` / `NSBOFF` / `NSBQSTN`

### 4.10 RI-connected amp (`CAP`)

When the profile has an RI amp, the app wraps amp commands in `CAP`: `CAPPWRTG`, `CAPMVLUP`, `CAPMVLDOWN`, `CAPAMTTG`, `CAPSLIUP`, `CAPSLIDOWN`.

---

## 5. Capability profile (NRI XML)

Reply to `NRIQSTN`, or bundled at `assets/devicelist/<year>/<MODEL>_<AREA>.xml`. It drives everything the UI shows. Example (TX-NR609, DX):

```xml
<device id="TX-NR609">
  <model>TX-NR609</model><destination>Dx</destination><year>2011</year>
  <zonelist count="2">
    <zone id="1" value="1" name="Main"  volmax="100" volstep="1" />
    <zone id="2" value="1" name="Zone2" volmax="100" volstep="1" />
  </zonelist>
  <selectorlist count="13">
    <selector id="10" value="1" name="BD/DVD" zone="FF" iconid="10" />
    <selector id="2B" value="1" name="NET"    zone="FF" iconid="2B" />
    <selector id="80" value="1" name="Source" zone="FE" iconid="80" />  ...
  </selectorlist>
  <controllist>
    <control id="Bass"   value="1" zone="1" min="-10" max="10" step="2" />
    <control id="Treble" value="1" zone="1" min="-10" max="10" step="2" />
    <control id="Center Level"    value="1" min="-12" max="12" step="1" />
    <control id="Subwoofer Level" value="1" min="-15" max="12" step="1" />
    <control id="LMD Movie/TV" value="1" code="MOVIE" />   ...
    <control id="TUNER Control" value="1" /> <control id="Cursor" value="1" />
    <control id="Home" value="1" /> <control id="Menu" value="1" />
    <control id="BD Control(CEC)" value="1" /> <control id="TV Control(CEC)" value="1" />
  </controllist>
</device>
```

- `selector@zone` is a bitmask: Main = 1, Z2 = 2, Z3 = 4, Z4 = 8. `FF` = all, `FE` = all except main.
- `value="0"` means the item is hidden or disabled.
- Control IDs the official app uses: `Bass`, `Treble`, `Center Level`, `Subwoofer Level`, `Subwoofer1 Level`, `Subwoofer2 Level`, `Tone(Front)`, `Tone(Front Wide)`, `Tone(Front High)`, `Tone(Center)`, `Tone(Surround)`, `Tone(Surround Back)`, `Tone(Subwoofer)`, `Tone Direct`, `Phase Matching Bass`, `Music Optimizer`, `LMD Movie/TV`, `LMD Music`, `LMD Game`, `LMD THX`, `LMD Stereo`, `LMD Direct`, `LMD Pure Audio`, `TUNER Control`, `TUNER Freq Control`, `Info`, `Cursor`, `Home`, `Menu`, `Setup`, `Quick`, `BD Control(CEC)`, `TV Control(CEC)`, `CD Control`, `CD Control(RI)`

**If your receiver doesn't answer `NRIQSTN`** (common on pre-2011 models), use the bundled XML for your model and area from `reference/devicelist/`. That's what the official app does.

---

## 6. Verified on the real receiver

These were read-only probes: only `ECNQSTN`, `…QSTN` queries and `NRIQSTN`. No set commands were sent.

**Discovery reply** (UDP unicast `!xECNQSTN`):
```
header: 49 53 43 50 | 00 00 00 10 | 00 00 00 26 | 01 00 00 00
payload: !1ECNTX-NR525/60128/DX/0009B0D65FFB  0x19 \r \n   + zero padding to 256 bytes
```
- Model **TX-NR525**, year **2013**, North America. It isn't in the bundled known-device list, so the official app sends `NRIQSTN` (which works).
- The ECN reply ends with **`0x19`**, not `0x1A`. Use the header's data size and ignore the zero padding after it.

**Query replies over TCP** (each reply is `!1<CMD><PARAM> 0x1A \r\n`):

| Query | Reply | Meaning |
|---|---|---|
| `PWRQSTN` | `PWR01` | main on |
| `ZPWQSTN` | `ZPW00` | zone 2 off |
| `PW3QSTN` | `PW3N/A` | **`N/A` = unsupported** (or not available in the current state) |
| `MVLQSTN` | `MVL1C` | volume 28 (hex) |
| `AMTQSTN` | `AMT00` | |
| `SLIQSTN` | `SLI10` | BD/DVD |
| `ZVLQSTN` | `ZVLN/A` | zone 2 has no volume (`volmax="0"` in NRI, so it's a fixed/powered zone) |
| `SLZQSTN` | `SLZ80` | zone 2 follows Source |
| `LMDQSTN` | `LMD01` | Direct |
| `TFRQSTN` | `TFRB00T00` | |
| `CTLQSTN` | `CTL+5` | +5 dB, 1-digit signed hex format |
| `SWLQSTN` | `SWL00` | |
| `TUNQSTN` | `TUN09730` | 97.3 MHz |
| `PRSQSTN` | `PRS00` | no preset active |
| `IFAQSTN` | `IFAHDMI 1,PCM,48 kHz,2.0 ch,Direct,2.0 ch,` | |
| `NSBQSTN` | `NSBON` | network standby on, so power-on over the network works |
| `CECQSTN` | `CEC01` | |
| `DIMQSTN` | `DIM01` | |
| `PMBQSTN` / `MOTQSTN` | `PMB00` / `MOT00` | |
| `IFVQSTN`, `DIRQSTN` | *(no reply)* | unsupported commands may get **no reply at all**, so don't block on replies |
| `NRIQSTN` | ~7 KB XML | saved as `TX-NR525_DX_nri.xml` |

**NRI quirks seen on this unit:**
- Hex IDs are **lowercase** (`2b`, `0e`). Parse case-insensitively and send uppercase (`SLI2B`).
- Selector names are **space-padded** (`"BD/DVD    "`). Trim them.
- `selector@zone` uses bit `0x80` as well (`zone="83"` on NET/USB). Mask with `0x0F` for zones.
- Duplicate selector IDs can appear with `value="0"`. Skip disabled entries.
- The preset list includes `band` and `freq` for all 40 presets, so you can show preset frequencies without probing.
- Enabled controls: Bass/Treble (±10 in steps of 2), Center (±12), Subwoofer (−15…+12), PMB, LMD Movie/Music/Game/Stereo, Tuner, Info, Cursor, Home, Quick, BD/TV CEC control. Disabled: Menu, Direct, Pure Audio, THX, RI, CD.
- Main zone `volmax="80"`.

### 6.1 Listening-mode probe

Receiver powered on from standby, input BD/DVD with no signal (`IFAAnalog,,,,Direct,2.0 ch,`). Each `LMD<code>` was sent and the echo recorded, then the original `LMD01` was restored and the unit put back in standby.

- **Accepted (echo matches):** `00` Stereo, `01` Direct, `03` Film, `05` Action, `06` Musical, `08` Orchestra, `09` Unplugged, `0A` Studio-Mix, `0B` TV Logic, `0C` All Ch Stereo, `0D` Theater-Dimensional, `0E` Game-Sports, `0F` Mono, `13` Full Mono, `80` PLII Movie, `81` PLII Music, `82` Neo:6 Cinema, `83` Neo:6 Music, `86` PLII Game.
- **Redirected:** `02` Surround → `LMD80`.
- **Rejected (`LMDN/A`, front display shows "Not Available"):** `04 07 11 12 14 15 16 1F 40 41 42 84 85 87 88 89 8A 8B 8C 90 91 92 93 94`.
- Rejection is an explicit `LMDN/A` reply, not silence or a resend of the current mode.
- Not yet tested: DTS bitstream input, where `40` Straight Decode (and maybe `90` PLIIz Height) should become available.

### 6.2 What the receiver pushes, 2026-11-29 (listen-only connection)

A connection that sent nothing logged every inbound message while the user changed sources and used the IR remote:

- **Pushed:** `MVL` for every volume step from the remote, and `LMD` when the receiver changes mode by itself. Switching from a Dolby D+ 7.1 stream (Straight Decode) to YouTube stereo pushed `LMD80`, the mode it remembers for 2.0. `NLSC-P` arrives now and then. Earlier sessions also showed `SLI`, `PWR` and others as echoes.
- **Not pushed: `IFA`.** The format change itself never arrived, even 30 s later. Starting another Dolby D+ 7.1 movie produced no messages at all.
- **Replies go to every connection.** A query from another client shows up on all of them.

So a format change is only visible when it also changes the mode. The app re-queries `IFA` after `LMD` and `SLI` changes and also polls it every 10 s while the receiver is on.

---

## 7. Appendix: behavior that depends on model year (`<year>` in NRI)

The official app changes behavior based on the year in the profile. Your TX-NR525 is **2013**.

| Condition | Behavior |
|---|---|
| ≤ 2009 | Old NET UI (`NET_OLD`). UPnP/SSDP is needed to find the unit. |
| ≤ 2011 | Shows a "model restriction" notice. Bundled profiles exist for 2008–2012. |
| < 2012 | NET keys use the zone command (`NTC`/`NTZ`/`NT3`/`NT4`). |
| 2012+ | NET lists use the XML list API `NLA`; older models use `NLSL<line>`. |
| < 2013 | NET playback uses the older status handling. |
| ≥ 2013 | Enables newer device features. |
| ≥ 2014 | Preset names/frequencies come from the NRI `<presetlist>`, and `sPS…` name queries are used. Earlier models ignore the NRI preset list, but your 2013 unit returns it, so you can use it. Popups (`POP`/`NCP`) use the v1 XML format. |
| ≥ 2015 (or Japan) | FM frequency shown with 1 decimal place instead of 2. TV2 selector supported. |
| ≥ 2016 | Speaker levels use 2-digit 0.5 dB values (`SWL+06`). Display button labelled "INFO". New NET top menu. |

Model-specific exceptions: `T-4070`, `CR-N755`, `CR-N765`, `C-N7050`, `CD-P800NT` and `CD-240` turn off some audio features. `CD-P800NT` and `C-N7050` use unit type `'4'`.

**Network service IDs** (`NSV` / NRI `netservice@id`, hex):
`00` DLNA · `01` My Favorites · `02` vTuner · `03` SiriusXM · `04` Pandora · `05` Rhapsody · `06` Last.fm · `07` Napster · `08` Slacker · `09` Mediafly · `0A` Spotify · `0B` AUPEO! · `0C` radiko · `0D` e-onkyo · `0E` TuneIn · `0F` MP3tunes · `10` Simfy · `11` Home Media · `12` Deezer · `18` AirPlay · `1B` TIDAL · `EE` Demo · `F0` USB Front · `F1` USB Rear · `F2` Internet Radio · `F3` NET top menu · `F4` Bluetooth · `FF` none

**CEC color keys** (`CTV`/`CDV` + `A`–`D`; the mapping changes by region):
A = red (US/EU), blue (JP) · B = green (US/EU), red (JP) · C = blue (US), yellow (EU), green (JP) · D = yellow (US), blue (EU), yellow (JP)

**Bundled profiles**: copied to `reference/devicelist/<year>/<MODEL>_<AREA>.xml` (2009–2012 models plus `DEMO.xml`). Use them as fallbacks for receivers that don't answer `NRIQSTN`. When the area is `XX` and no file exists, the app tries `MX`.


---

## 8. Feature spec for the TX-NR525 remote

Ranges come from the receiver's own NRI (`TX-NR525_DX_nri.xml`). Every set command is echoed back with the new value, so update the UI from the echo, not from what you sent.

### 8.1 Audio adjustments

| Control | Query | Set | Range / encoding |
|---|---|---|---|
| Front bass | `TFRQSTN` → `TFRB+4T-2` | `TFRB+4` (or `TFRBUP` / `TFRBDOWN`) | −10…+10, **step 2**. Signed 1-digit hex: `-A -8 -6 -4 -2 00 +2 +4 +6 +8 +A` |
| Front treble | same reply | `TFRT-2` (or `TFRTUP` / `TFRTDOWN`) | same |
| Center level | `CTLQSTN` → `CTL+5` | `CTL+5`, `CTLUP` / `CTLDOWN` | −12…+12 dB, step 1. `-C`…`00`…`+C` |
| Subwoofer level | `SWLQSTN` → `SWL00` | `SWL-3`, `SWLUP` / `SWLDOWN` | −15…+12 dB, step 1. `-F`…`00`…`+C` |
| Phase Matching Bass | `PMBQSTN` → `PMB00` | `PMB01` / `PMB00` (`PMBTG` toggles) | |
| Music Optimizer | `MOTQSTN` → `MOT00` | `MOT01` / `MOT00` (`MOTUP` toggles) | |

Encoding helper: `fun lvl(n: Int) = if (n == 0) "00" else (if (n > 0) "+" else "-") + abs(n).toString(16).uppercase()`.
Parse with: sign + hex digits.

Notes:
- `CTL` and `SWL` are "temporary" levels. They're the same values the receiver's own front-panel level buttons change.
- Some modes ignore these settings (for example Direct and Pure Audio bypass tone controls). The receiver still accepts and echoes the value.

### 8.2 Listening mode: a direct selector instead of cycling

The official app only sends `LMDMOVIE`, `LMDMUSIC`, `LMDGAME` and `LMDSTEREO`. Each one makes the receiver **cycle to the next mode in that group**. The protocol also accepts a direct code, `LMD<hex>`, so a second "mode selector" list (like the input list) is possible:

| Group | Likely candidates for a 2013 7.2 AVR (Dolby PLIIz, DTS Neo:6, Theater-Dimensional) |
|---|---|
| Basic | `00` Stereo · `01` Direct · `0C` All Ch Stereo · `0F` Mono · `13` Full Mono |
| Movie | `80` PLII Movie · `82` Neo:6 Cinema · `90` PLIIz Height · `0D` Theater-Dimensional · `03` Film · `05` Action · `07` Mono Movie |
| Music | `81` PLII Music · `83` Neo:6 Music · `06` Musical · `08` Orchestra · `09` Unplugged · `0A` Studio-Mix |
| Game | `86` PLII Game · `03`/`05`/`06`/`0E` Game-RPG / Action / Rock / Sports |
| Decoder | `40` Straight Decode (native Dolby/DTS) · `02` Surround |

**This list is not verified.** The full `LMD` table has about 80 codes, and the eISCP database marks every one as supported on all models. What the receiver actually accepts also depends on the **current input signal**: 2-channel PCM, Dolby Digital 5.1 and DTS each allow a different set, and speaker setup changes it too (no surround-back speakers means no PLIIx). Expected receiver behavior:
- A valid mode comes back as `LMD<that code>`.
- An invalid mode probably comes back with the **current** mode, or `N/A`.

Suggested UI:
1. Show a mode list grouped like the table above.
2. Send `LMD<code>`. If the echo differs from what you sent, grey that mode out for the current input format (the first field of `IFA`, e.g. `HDMI 1,PCM,…`) and cache that per format.
3. Keep the MOVIE/MUSIC/GAME cycle buttons as a fallback.
4. Re-query `LMDQSTN` and `IFAQSTN` when the input changes. The receiver may switch modes on its own when the signal format changes.

### 8.3 Remotes

**Receiver** (`OSD`, all enabled in the NRI except Menu):

| Key | Command |
|---|---|
| ▲ ▼ ◀ ▶ / Enter | `OSDUP` `OSDDOWN` `OSDLEFT` `OSDRIGHT` / `OSDENTER` |
| Return / Exit | `OSDEXIT` |
| Home | `OSDHOME` |
| Quick setup | `OSDQUICK` |
| Setup | `OSDMENU` (the NRI has `Menu value="0"`, but the physical remote's Setup key is this command) |
| Audio / video adjust | `OSDAUDIO` / `OSDVIDEO` (in the spec but not used by the official app) |
| Display | `DIFTG` |
| Dimmer | `DIMDIM` (cycles). Direct: `DIM00`/`01`/`02`/`03` |
| Power, mute, volume, input | `PWR01`/`00`, `AMT01`/`00`, `MVLUP`/`MVLDOWN`/`MVL<hex 00-50>`, `SLI<id>` (§4) |

**Blu-ray/DVD player over HDMI-CEC** (`CDV`; NRI `BD Control(CEC)=1`):
`CDVPOWER CDVPLAY CDVPAUSE CDVSTOP CDVFF CDVREW CDVSKIP.F CDVSKIP.R CDVTOPMENU CDVMENU CDVSETUP CDVDISP CDVRETURN CDVCLEAR CDVUP CDVDOWN CDVLEFT CDVRIGHT CDVENTER CDV0`…`CDV9` `CDVA`…`CDVD`

**TV over HDMI-CEC** (`CTV`; NRI `TV Control(CEC)=1`):
`CTVPOWER` (also `CTVPWRON` / `CTVPWROFF`) `CTVINPUT CTVCHUP CTVCHDN CTVVLUP CTVVLDN CTVMUTE CTVGUIDE CTVSETUP CTVDISP CTVPREV CTVRETURN CTVCLEAR CTVUP CTVDOWN CTVLEFT CTVRIGHT CTVENTER CTV0`…`CTV9` `CTVA`…`CTVD`

CEC notes:
- Requires `CEC01` (the receiver reports it's on).
- **No reply** comes back. Send and forget, and don't wait for an echo.
- The player commands go to whichever CEC device is on the current input. Switch to BD/DVD (`SLI10`) first if needed.
- How well these work depends on the TV and player brand; CEC support varies a lot.

---

## 9. Recommendations for a new remote app

1. Discover with a UDP broadcast of `!xECNQSTN`, then add a manual-IP fallback. Android needs a `WifiManager.MulticastLock` and must send broadcasts from the Wi-Fi interface.
2. Hold one TCP socket. Run a reader coroutine that frames packets and turns them into `(cmd, param)` events, which drive a single state store.
3. Run a writer queue with **≥100 ms spacing** and coalescing for absolute volume and tone values.
4. On connect, load the profile (bundled XML or `NRIQSTN`), then query power, volume, mute, input, tone and LMD.
5. Treat replies as state, not request results. The knob, the IR remote and other apps all push updates.
6. Reconnect automatically. In standby without Network Standby, the receiver stops listening.
