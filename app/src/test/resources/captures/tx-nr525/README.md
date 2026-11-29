Raw captures from a TX-NR525 (DX, 2013, firmware 1060-9110-0000-), taken 2026-11-29
with read-only queries only.

- `ecn_reply.bin`: one UDP datagram answering `!xECNQSTN` (header + payload ending in
  0x19 \r\n + zero padding to 255 bytes).
- `session_standby.bin`: the raw inbound TCP byte stream, receiver in standby, after sending
  the queries in `session_standby.queries.txt` in that order. `IFVQSTN` and `DIRQSTN` got
  no reply at all.
