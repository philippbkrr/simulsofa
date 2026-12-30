# Contributing to SimulSofa

Thank you for helping. Issues and pull requests are welcome in English or German.

## Device reports

These help most and need no code. Open an issue with:

- TV or stick, and its Android version
- streaming app and its version
- whether SimulSofa shows a position
- whether pause, play and seek work
- how you tested

A result like "does not work" is just as useful. `tools/tv.sh report <tv-ip> <name>` collects most of this from a debug build (needs `zsh` and `adb`). Read the report before you post it, and remove IP addresses, film titles and anything else private.

## Code

1. For larger changes, open an issue first so nobody does the work twice.
2. Keep each pull request to one topic and explain why the change is needed.
3. Run the tests:

   ```bash
   python3 -m unittest discover -s relay/tests
   ./gradlew :app:testDebugUnitTest
   ```

4. Say what you tested, on which device, and what you did not test.
5. Write new code comments in English. Existing German ones can stay.

You can test without a second TV. Start a local relay, then a simulated leader with any room code from the app:

```bash
PORT=8080 python3 relay/relay_ws.py
python3 -I tools/ws_fake_leader.py ws://127.0.0.1:8080/ws <room-code> --pkg com.google.android.youtube.tv --script "20:pause,28:play,60:end"
```

On the TV, enter `ws://<your-computer-ip>:8080/ws` in a debug build, join as follower and start a video in YouTube. For another streaming app, change `--pkg` to its package name.

## Limits

We do not accept changes that

- transmit or record picture or sound from streaming services
- bypass DRM, regional restrictions or subscriptions
- ask for, store or transmit streaming account credentials
- send more data to the relay than synchronisation needs

Measurements always need the device, the app version and the method. Please don't claim support that nobody has tested.

## License and sign-off

Contributions are licensed under [AGPL-3.0](LICENSE) including the [additional permission for Apple's App Store](LICENSE-EXCEPTION.md), like the project. You keep your copyright.

Every commit must be signed off with `git commit -s`. This confirms the [Developer Certificate of Origin](https://developercertificate.org/): you wrote the change or have the right to submit it. If AI tools wrote substantial parts, mention it in the pull request.

## Working together

Be respectful, and criticise the work, not the person. Harassment and discrimination are not tolerated. The maintainer may remove such posts and block their authors.
