# release signing

**2026-12-28 to 2026-12-29** — the signed v0.10.0 release was installed on the user's phone.
the CI certificate fingerprint matched the release key generated on the MacBook.

**backup pending.** the key exists only on the MacBook and in GitHub Actions secrets.
the password is not yet in a password manager. continue with step 2 for the existing key.

never put a key, a password, or the base64 of a key into this repository, an issue, a chat, or a
log. this file names the secrets, and never holds their values.

## what depends on the key

android updates an installed app only with a build signed by the same key. if the key is lost, no
update can be installed any more: everyone has to uninstall first, which deletes clients, grants,
the blocklist, and the audit log. if it leaks, someone else can sign an "update" that android
accepts, for an app that can read and control the screen.

debug builds (`make build`, ci) are signed with a debug key of the machine that made them. going
from a debug build to a release build takes an uninstall, and so may going from one machine's debug
build to another's.

## 1. make the key

once, on a trusted machine with a jdk, and outside of any checkout. `keytool` asks for the
password: do not pass it as an argument, or it ends up in the shell history. take a long random
one from a password manager.

```sh
umask 077
mkdir -p ~/.local/share/secrets/phonemcp
keytool -genkeypair -v -storetype PKCS12 \
    -keystore ~/.local/share/secrets/phonemcp/release.jks \
    -alias phonemcp -keyalg RSA -keysize 4096 -validity 10000
```

the name it asks for (CN and so on) is in every apk for anyone to read, so put in only what may be
public. a pkcs12 keystore has one password for the store and the key.

note the fingerprint of the certificate. it is not secret, and tells later whether a key or an apk
is the right one:

```sh
keytool -list -v -keystore ~/.local/share/secrets/phonemcp/release.jks -alias phonemcp
```

## 2. back it up offline

- copy `release.jks` to two offline media (such as encrypted usb sticks), kept in different places.
- keep the password in a password manager, and a copy of it offline, apart from the keystore.
- write the alias (`phonemcp`) and the SHA-256 fingerprint next to it.
- test each copy: run the `keytool -list` command above on it, and compare the fingerprint.

github is no backup: a secret cannot be read back once it is set.

## 3. set the github secrets

in the fork's own repository (settings > secrets and variables > actions):

| secret | holds |
| --- | --- |
| `PHONEMCP_KEYSTORE_BASE64` | the keystore file, as base64 on one line |
| `PHONEMCP_KEYSTORE_PASSWORD` | the keystore password |
| `PHONEMCP_KEY_ALIAS` | the alias, `phonemcp` |
| `PHONEMCP_KEY_PASSWORD` | the key password: the same as the keystore's |

or with `gh`, from a checkout whose remote is the fork. the first command takes the keystore from
a pipe, and the others ask for the value, so none of it is in the shell history:

```sh
base64 -w0 < ~/.local/share/secrets/phonemcp/release.jks | gh secret set PHONEMCP_KEYSTORE_BASE64
gh secret set PHONEMCP_KEYSTORE_PASSWORD
gh secret set PHONEMCP_KEY_ALIAS
gh secret set PHONEMCP_KEY_PASSWORD
gh secret list    # names only
```

whoever can push a tag, or change a workflow on a branch, can use these secrets. limit who has
write access.

## 4. release

`.github/workflows/release.yml` runs only when a `vX.Y.Z` tag is pushed. without the secrets it
fails before it builds, and publishes nothing. setting them is what arms it: from then on a tag is
a release. the tag has to match the version in `app/build.gradle.kts` (see
[CONTRIBUTING.md](../../CONTRIBUTING.md)).

compare the "SHA-256 digest" in the log of the step "confirm the apk carries the release key" with
the fingerprint from step 1 before anyone installs the first release.

## signing on your own machine

the build reads other names than the secrets have: `_PASS`, not `_PASSWORD`, and the path of the
file. without `PHONEMCP_KEYSTORE`, or if there is no file at that path, the apk is unsigned.

```sh
export PHONEMCP_KEYSTORE=~/.local/share/secrets/phonemcp/release.jks
export PHONEMCP_KEY_ALIAS=phonemcp
printf 'keystore password: '; stty -echo; read -r PHONEMCP_KEYSTORE_PASS; stty echo; echo
export PHONEMCP_KEYSTORE_PASS PHONEMCP_KEY_PASS="$PHONEMCP_KEYSTORE_PASS"
make release
unset PHONEMCP_KEYSTORE_PASS PHONEMCP_KEY_PASS
```
