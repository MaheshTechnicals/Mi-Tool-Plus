# Security Policy

## Supported versions

Only the **latest release** receives security fixes. Please update before reporting.

## Reporting a vulnerability

**Please do not open a public issue for security problems.**

Report privately with GitHub's **[Report a vulnerability](https://github.com/MaheshTechnicals/Mi-Tool/security/advisories/new)** form (Security tab → *Report a vulnerability*). Include:

- What the problem is and which version is affected
- Steps to reproduce, or a short proof of concept
- The impact you expect (for example account token exposure or unsafe flashing)

You will get a first answer within about 7 days. Once a fix is released, you will be credited in the release notes unless you prefer to stay anonymous.

## What counts

Examples of in-scope problems:

- Leaking or mishandling Xiaomi account tokens, cookies or the stored session
- Sending credentials to a host that is not an official Xiaomi service
- Path traversal or unsafe file writes while extracting ROM archives
- Bypassing the codename or anti-rollback safety checks

Out of scope: social engineering, issues that need a rooted or already compromised phone, and problems in third-party services.

## Things to know

- Account tokens are encrypted with the Android Keystore and the app disables Android backup.
- Never post your `passToken`, `serviceToken`, `new_bbs_serviceToken` or cookies in an issue or log. Redact them first.
