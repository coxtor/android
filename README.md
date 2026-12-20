# Home Assistant Companion for Android, with UnifiedPush

> **This is an unofficial fork.** It is the official Home Assistant Companion app with one addition: notifications can be delivered through a [UnifiedPush](https://unifiedpush.org) distributor (for example ntfy) instead of Google Firebase. It is meant for de-Googled phones and anyone who wants push without Google.

## Why this fork exists

UnifiedPush support was proposed upstream in [home-assistant/android#7555](https://github.com/home-assistant/android/pull/7555). The maintainers explained that they plan to rework the whole `mobile_app` integration and the notification system from scratch, and don't want to add another push path to the integration they intend to replace, so I closed the PR for now. UnifiedPush is being considered for that rework; progress is tracked in [home-assistant/android#7955](https://github.com/home-assistant/android/issues/7955).

Until an official variant arrives, I use this build myself and keep it up to date with upstream. Bug reports and questions are welcome in the [issues](../../issues), and I'll respond. Once the official app supports UnifiedPush, this fork will point there and stop being maintained.

## Installing

Download the APK from the [releases](../../releases). It is the `minimal` flavor (no Google Play Services) and:

- uses its own package ID, `io.homeassistant.companion.android.minimal.unifiedpush`, so it installs next to the official app and has to be set up from scratch
- is signed with my own key, not Home Assistant's, and updates only when you install a newer release from here
- needs a UnifiedPush distributor app on the phone; pick it under Settings in the app
- works with a stock Home Assistant server and [ntfy](https://ntfy.sh) as the distributor; the server must be able to reach the ntfy server
- only partly works with stricter distributors such as Sunup: registering and switching work, but delivery from Home Assistant fails, because Core posts plain JSON to the push endpoint while they require an encrypted WebPush request (RFC 8291). Notifications then only arrive while the app's persistent WebSocket connection is up. The app already hands its WebPush keys to Core, so full support needs a change on the Core side, not in the app

## Building it yourself

You don't have to trust my key: you can build and sign the app yourself. You need JDK 21 and the Android SDK.

```bash
git clone https://github.com/coxtor/homeassistant-unifiedpush && cd homeassistant-unifiedpush
cp .github/mock-google-services.json app/google-services.json
keytool -genkeypair -keystore my.jks -alias me -keyalg RSA -keysize 4096 -validity 10000
APPLICATION_ID_SUFFIX=.unifiedpush VERSION_CODE=$(date +%Y%m%d%H) \
KEYSTORE_PATH=$PWD/my.jks KEYSTORE_ALIAS=me KEYSTORE_PASSWORD=... KEYSTORE_ALIAS_PASSWORD=... \
./gradlew :app:assembleMinimalRelease
```

The APK ends up in `app/build/outputs/apk/minimal/release/`. A build signed with your own key can't update one signed with mine (or the other way round), so switching between them means uninstalling and setting the app up again.

Everything below is the upstream README.

---

## Home Assistant Companion for Android

[![Build Status](https://github.com/home-assistant/android/actions/workflows/onPush.yml/badge.svg)](https://github.com/home-assistant/android/actions/workflows/onPush.yml)
[![E2E Status](https://github.com/home-assistant/android/actions/workflows/e2e.yml/badge.svg)](https://github.com/home-assistant/android/actions/workflows/e2e.yml)
[![Play Store](https://img.shields.io/badge/Play%20Store-Download-blue?logo=google-play)](https://play.google.com/store/apps/details?id=io.homeassistant.companion.android)
[![Play Store Beta](https://img.shields.io/badge/Play%20Store%20Beta-Download-blue?logo=google-play)](https://play.google.com/apps/testing/io.homeassistant.companion.android)
[![Discord](https://img.shields.io/discord/330944238910963714?label=Discord&logo=discord)](https://discord.gg/c5DvZ4e)
[![Stars](https://img.shields.io/github/stars/home-assistant/android?style=social)](https://github.com/home-assistant/android/stargazers)

Welcome to the **Home Assistant Companion for Android**! This is the official Android app for [Home Assistant](https://www.home-assistant.io/), a powerful open-source home automation platform. Join us in building an app used by millions of users worldwide.

---

## Features

- **Control Your Smart Home**: Seamlessly interact with your Home Assistant instance.
- **Native Android Experience**: Leverage Android-specific features like widgets, notifications, and location tracking.
- **Customizable**: Tailor the app to your needs with themes, dashboards, and more.
- **Open Source**: Contribute to a project that empowers users to take control of their smart homes.

## Get the app

- **[Download from the Play Store](https://play.google.com/store/apps/details?id=io.homeassistant.companion.android)**
  Join the [Play Store Beta](https://play.google.com/apps/testing/io.homeassistant.companion.android) to test new features early.
- **Other Stores**: The app is also available in other app stores.

## Documentation

Looking for help? Check out the [Home Assistant Companion Documentation](https://companion.home-assistant.io/) for detailed guides on using the app.

## Report a bug or request a feature

Found a bug or have an idea for a new feature? Let us know!

- **[Open a Bug Report](https://github.com/home-assistant/android/issues/new?template=bug_report.yml)**
- **[Request a Feature](https://github.com/home-assistant/android/issues/new?template=feature_request.md)**

We appreciate your feedback and contributions to make the app even better!

## Contributing

We are thrilled to welcome contributions from the community! This app exists thanks to the incredible efforts of the Home Assistant community. Whether you're fixing bugs, adding new features, or improving documentation, your contributions make a difference.

Every contribution, big or small, is greatly appreciated. Together, we can make the Home Assistant Companion for Android even better!

### Getting started

1. Read the [Developer Guide](https://contributors.home-assistant.io/companion/android/).
2. Fork the repository and create a branch for your changes.
3. Submit a pull request and join the discussion!

## Join the community

Connect with other contributors and users in our vibrant **[Discord Community](https://discord.gg/c5DvZ4e)**: Join the **[#Android](https://discord.com/channels/330944238910963714/1346948551892009101)** channel to chat with developers and contributors.

## Star the repository

If you find this project useful, consider giving it a star on GitHub!
It helps others discover the project and motivates us to keep improving.

[![Home Assistant - A project from the Open Home Foundation](https://www.openhomefoundation.org/badges/home-assistant.png)](https://www.openhomefoundation.org/)
