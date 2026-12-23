# Releasing Keel

How a version goes from `main` to GitHub, F-Droid and Google Play. Every step is manual except
F-Droid's, which picks up new tags on its own. Run the commands from the repository root.

## Before you start

You need the release keystore described in `keystore.properties` (it lives in
`~/.android/keys/`), git commit signing set up (`main` only accepts signed commits, and the tag
is signed too), and the JDK that CI builds with (`java-version` in `.github/workflows/ci.yml`).
Build releases with that same JDK: F-Droid rebuilds every tag and only publishes Keel's APK if its
build matches yours byte for byte, and a different JDK can change the output. Your system default
Java may be newer, so set `JAVA_HOME` explicitly in the build step below.

## 1. Prepare the release in a pull request

On a branch, bump `versionCode` (by one) and `versionName` in `app/build.gradle.kts`, and add
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`. That file is the text the stores
show, and Play cuts it off at 500 characters. If the release changes what Keel supports, update
`README.md` and `fastlane/metadata/android/en-US/full_description.txt` in the same PR.

Merge it like any other PR, then update your local `main`:

```sh
git switch main && git pull
grep -E "versionCode|versionName" app/build.gradle.kts
```

## 2. Build and check the signed APK

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew clean testDebugUnitTest assembleRelease
```

With `keystore.properties` present the APK comes out signed, at
`app/build/outputs/apk/release/app-release.apk`. Leave it there until the release is published:
another `clean` or release build overwrites it, and the checksum in the release notes has to match
the file you upload.

Check the signing certificate before going further. The SHA-256 must be `47ba2ba3...603eda`, the
value in `AllowedAPKSigningKeys` in `docs/store/com.arceusvault.keel.yml`:

```sh
~/Android/Sdk/build-tools/36.1.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk | grep SHA-256
```

## 3. Tag the release

The tag must point at the commit you just built, which is the tip of `main`:

```sh
git tag -s vX.Y.Z -m "Keel X.Y.Z"
git push origin vX.Y.Z
```

F-Droid only looks at tags that match `v` followed by digits and dots, so keep that format.

## 4. Publish the GitHub release with the APK attached

Copy the APK outside the repository under the name F-Droid expects (`keel-X.Y.Z.apk`, from the
`Binaries` line in the F-Droid metadata) and write its checksum. Copying it out matters: `.apk`
files in the repository root aren't ignored by git.

```sh
cp app/build/outputs/apk/release/app-release.apk /tmp/keel-X.Y.Z.apk
(cd /tmp && sha256sum keel-X.Y.Z.apk > keel-X.Y.Z.apk.sha256 && cat keel-X.Y.Z.apk.sha256)
```

Create the release and attach both files in one command, so it's never public without them:

```sh
gh release create vX.Y.Z /tmp/keel-X.Y.Z.apk /tmp/keel-X.Y.Z.apk.sha256 --title "Keel X.Y.Z" --notes-file notes.md
```

`notes.md` follows the format of earlier releases: the changelog text, then the checksums, then
the disclaimer. Write it outside the repository too, or delete it afterwards.

````md
<changelog text>

Verify the download before installing:

```
SHA-256 (APK):          <from keel-X.Y.Z.apk.sha256>
Signing certificate:    47:BA:2B:A3:EA:64:C6:EF:9B:53:26:73:25:C5:CE:B1:AC:95:96:5F:AE:C9:19:87:BD:6F:E2:D5:EA:60:3E:DA
```

Keel is not affiliated with TrueNAS or iXsystems.
````

Then check what users and F-Droid will actually download:

```sh
cd /tmp && curl -sLO https://github.com/ah410/keel/releases/download/vX.Y.Z/keel-X.Y.Z.apk \
  && curl -sLO https://github.com/ah410/keel/releases/download/vX.Y.Z/keel-X.Y.Z.apk.sha256 \
  && sha256sum -c keel-X.Y.Z.apk.sha256
```

Once that says `OK`, delete the files in `/tmp`.

## 5. F-Droid

Nothing in this repository is read by F-Droid. Its copy of the metadata lives in
[fdroiddata](https://gitlab.com/fdroid/fdroiddata/-/blob/master/metadata/com.arceusvault.keel.yml),
and because it sets `AutoUpdateMode: Version` with `UpdateCheckMode: Tags`, F-Droid's bot notices
the new tag, adds the build entry and bumps `CurrentVersion` itself. Its build server then builds
the tag, downloads the APK from the release, and publishes Keel's signed APK if the two match.
This usually takes a few days. If the builds differ, the build log on F-Droid says so; see
`docs/store/f-droid.md`.

To keep the reference copy in `docs/store/com.arceusvault.keel.yml` in step, add a build entry at
the bottom of `Builds` (oldest first, blank line between entries) with the new `versionName`,
`versionCode` and the full commit hash from `git rev-parse vX.Y.Z^{commit}`, and update
`CurrentVersion` and `CurrentVersionCode`. Open that as a `docs:` pull request.

## 6. Google Play

Upload the app bundle from `./gradlew bundleRelease`
(`app/build/outputs/bundle/release/app-release.aab`), built with the same JDK. Signing and the
listing are covered in `docs/store/google-play.md`.

## 7. Close the loop

Reply on any issues the release fixes, with a link to the release. Pull requests that said
"Fixes #N" already closed their issues when they merged; release notes can't close issues.

## Things that have gone wrong before

- A release was published with no files attached, so F-Droid's download URL returned 404.
  Creating the release with the files in the same command (step 4) prevents it. If it happens,
  upload the untouched build output with `gh release upload vX.Y.Z ...`.
- GitHub's "Update branch" button on a pull request makes an unsigned merge commit, which `main`
  then refuses. Rebase and re-sign instead:
  `git rebase --exec 'git commit --amend --no-edit -S' origin/main`, then push with
  `--force-with-lease`.
- Building with a newer default Java (27) fails in AGP's `jlink` step. Set `JAVA_HOME` as in step 2.
