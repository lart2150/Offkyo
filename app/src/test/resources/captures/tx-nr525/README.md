Raw captures from a TX-NR525 (DX, 2013, firmware 1060-9110-0000-), taken 2026-11-29
with read-only queries only.

- `ecn_reply.bin`: one UDP datagram answering `!xECNQSTN` (header + payload ending in
  0x19 \r\n + zero padding to 255 bytes).
- `session_standby.bin`: the raw inbound TCP byte stream, receiver in standby, after sending
  the queries in `session_standby.queries.txt` in that order. `IFVQSTN` and `DIRQSTN` got
  no reply at all.
- `session_on_pcm_plii.bin`: same queries with the receiver on, BD/DVD sending PCM 2.0 and
  listening mode Dolby PLII Movie (`IFAHDMI 1,PCM,48 kHz,2.0 ch,Dolby PLII Movie,4.1 ch,`).
  Starts with an unsolicited `NLSC-P` push. Output is 4.1 because the center speaker is
  switched off on this unit.

Also observed verbatim (logcat, 2026-11-29) with a Dolby Digital Plus 5.1 source:
`IFAHDMI 1,Dolby D +,48 kHz,5.1 ch,Dolby D +,4.1 ch,` with `LMD40` (Straight Decode).

- `session_on_71.bin`: same queries while streaming a Dolby Digital Plus **7.1** source
  (`IFAHDMI 1,Dolby D +,48 kHz,7.1 ch,Dolby D +,4.1 ch,`, `LMD40` Straight Decode, `PMB01`).
  Another client (the app on an emulator) was connected and querying at the same time, so
  most replies appear twice: the receiver sends every reply to **all** open connections.
