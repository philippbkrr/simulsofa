# Security

Please do not report vulnerabilities in a public issue. Use **Security → Report a vulnerability** in this repository instead. The report is then visible only to you and the maintainers.

Include the affected version, the steps to reproduce the problem and what an attacker could do. Reports in English or German are welcome.

Only the latest version receives fixes.

## Known limits

- Anyone who knows a room code can join that room and control playback.
- The relay operator can see the streaming app, position, play/pause and IP addresses.
- The home network mode in the debug build does not authenticate senders. The release build does not contain it.
