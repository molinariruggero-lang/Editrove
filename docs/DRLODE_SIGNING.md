# One-time signing setup

Use a trusted computer with Java keytool, GitHub CLI and OpenSSL. Run from a private directory outside the repository. Never commit the keystore or password. Keep a secure backup of both; future updates require the same key.

```bash
umask 077
gh auth login
PASS=$(openssl rand -hex 24)
printf '%s\n' "$PASS" > drlode-signing-password.txt
keytool -genkeypair -storetype PKCS12 -keystore drlode-signing.p12 -alias drlode -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Dr.Lode News" -storepass "$PASS" -keypass "$PASS"
base64 < drlode-signing.p12 | tr -d '\n' | gh secret set DRLODE_SIGNING_B64 --repo molinariruggero-lang/Editrove
printf '%s' "$PASS" | gh secret set DRLODE_SIGNING_PASSWORD --repo molinariruggero-lang/Editrove
unset PASS
```

Run Android CI on master once. The publish job only runs after successful tests/lint/debug build, only on the owned master, and never overwrites a release tag. The first signed release cannot replace an APK signed by a different debug key; export settings first, then uninstall the debug app and install the signed release once. Subsequent versions must increment versionCode and versionName and reuse the exact same signing key. The home updater checks SHA-256, package ID, higher versionCode and matching signing certificates before handing off to Android's installer. Android may still require install confirmation. Keep release APK and key backups.
