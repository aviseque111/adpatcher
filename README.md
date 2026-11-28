# AdPatcher (Android app)

An Android app that:
1. takes any number of GitHub ad-block repo links and downloads their domain lists (hosts, `||domain^`, plain lists),
2. lets you tick any number of those repos (or all of them) to use,
3. patches an **APK or an APK bundle** (`.apks`, `.xapk`, `.apkm`): every blocked hostname inside the app's code (DEX strings)
   and text assets is neutralised, every APK is re-signed with one key, the bundle is rebuilt in its original format,
4. saves the result to the folder you chose on first launch (and only there), then installs it
   (all matching splits in one session).

## Build it from Termux

1. Create a GitHub token: GitHub > Settings > Developer settings > Personal access tokens.
   Classic token with scopes **repo** and **workflow** is the easiest.
2. Unzip this project in Termux and run:

       cd AdPatcherApp
       bash termux-build.sh

   The script installs anything missing (git, curl, jq, unzip, coreutils), creates the repo
   `adpatcher` under your account, pushes the project, waits for the GitHub Actions build, downloads
   `AdPatcher.apk` into your Downloads folder and opens the installer.

   Options: `GITHUB_TOKEN=... REPO=myname VISIBILITY=private bash termux-build.sh`

The build itself runs on GitHub's servers (`.github/workflows/build.yml`), because Android's build tools
do not run natively on Termux. The signing key is cached there, so rebuilt versions keep the same key.

## Using the app
- First launch: choose a save folder (Android's folder picker; use "Create new folder", because Android does not
  allow the top-level Download or Android folders). **Change folder** at the top changes it later.
  Patched files are written only to that folder. While patching, scratch files live in the app's private cache and
  are deleted when the run ends.
- Paste one or more repo links (space/newline separated) and tap **Add repo(s)**.
- Tick the repos to use. **Select all / Select none** toggles every repo; **Update selected** and **Remove selected**
  work on all ticked repos at once. Patching uses exactly the ticked repos.
- **Patch APK / bundle**, pick the file, wait. For bundles the app installs the base APK plus the splits that match
  this phone (best ABI, nearest screen density, your languages). **Install last result** repeats the install.
- First install: Android asks you to allow AdPatcher to install apps.

## Patch report
When patching finishes the app shows (and logs) how many ad links it removed, how many unique ad domains that was,
the ten most frequent ones, and how many it could not change safely. For bundles the numbers cover every APK inside.
A count of 0 means the app keeps its ad addresses hidden (encrypted or downloaded at run time).

## Bundles
- `.apks` (bundletool / SAI), `.xapk`, `.apkm` and plain zips of APKs are detected by content, not by file name.
- All files inside other than APKs (manifest.json, toc.pb, icons, OBB) are copied unchanged.
- `.xapk` OBB/expansion files are kept in the rebuilt bundle but are not copied to `Android/obb` automatically
  (Android 11+ forbids it). Copy them by hand if the game needs them.
- `.aab` files cannot be installed on a phone; convert to `.apks` with bundletool first.

## Limits
- Only plain-text hostnames are caught. Obfuscated, encrypted or server-supplied ad config is untouched.
- The patched app is signed with the app's own key: uninstall the original first. Google sign-in,
  Play licence checks and Play Integrity may stop working.
- Some games hang when their ad SDK cannot connect. Test the result.
- Free storage needed: roughly 3x the size of the file you patch.
- Patch only apps you are allowed to modify.
