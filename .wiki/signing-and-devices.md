---
type: Rules
title: Signing and devices
description: Rules for release signing and for installing builds on physical devices.
---

# Signing and devices

Rules for projects that sign release packages or install builds on physical devices. This page is the optional `signing-and-devices` module of the [harness](../.agents/harness.md); enable it in `PROJECT_GUIDE.md` if the project builds signed packages or deploys to devices.

## Signing

- Ordinary development needs no publisher credentials. Do not request or copy the publisher's release keys or signing settings just to build or test.
- Keep release-signature verification intact. Developer-owned signing keys stay outside the checkout; never overwrite existing user signing settings.
- A self-signed or debug build is not an official release.
- Document how release signing is configured (without any secrets) in [development](development.md).

## Devices

- Install on a physical device only when authorized for that device.
- Never uninstall a user's app or change its application/package identity to make an installation pass.
- Report device checks with their exact scope; an emulator or simulator is not a physical device.
