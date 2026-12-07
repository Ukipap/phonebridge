# PhoneBridge

Android app that lets Claude control the phone: accessibility service (screenshots, taps, text, unlock)
+ local MCP server + Cloudflare quick tunnel (bundled cloudflared) with localtunnel fallback.
The current URL is published to a secret ntfy.sh topic shown in the app.

Build: put cloudflared-linux-arm64 at app/src/main/jniLibs/arm64-v8a/libcloudflared.so, then
`gradle assembleRelease`.

Signing: put your `keystore.jks` in the project root (it is not in the repo) and set
`PB_STORE_PASSWORD` and `PB_KEY_PASSWORD` in `~/.gradle/gradle.properties` or as environment variables.
