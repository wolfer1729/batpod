# Notice

Batpod is licensed under the Apache License 2.0 (see `LICENSE`).

The Tripper Pod Bluetooth protocol used in `protocol.js`, `heading.js` and the Android app
(`android/.../Protocol.java`, `Core.java`, `HeadingSource.java`): packet layouts, the CRC,
the handshake, the reply channel, the compass and navigation screens, the icon codes, the compass sector rules,
and the expected packet bytes in `test/protocol.test.js` and `test/ProtocolCheck.java`, come from
**wazetripper** by jnsdias (<https://github.com/jnsdias/wazetripper>), licensed under the Apache License 2.0.

The names of the text fields in Google Maps' navigation notification were learned from reading
GMapsParser by Marco Trevisan (<https://github.com/3v1n0/GMapsParser>, LGPL-3.0). No code from it is
included: `NavListener.java` and `NavParser.java` were written separately.

Not affiliated with, endorsed by or connected to Royal Enfield. "Royal Enfield" and "Tripper" are
names of their respective owners and are used here only to describe compatibility.
