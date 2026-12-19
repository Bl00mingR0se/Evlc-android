# E-VLC add-ons

An add-on is a small package that extends E-VLC. There are two kinds:

* **Script add-ons** are written in JavaScript. A script draws a screen of its own (More > Add-ons > Open) and can keep small
  settings, fetch data from servers it listed, and start playback of an address.
* **Theme packs** are one `.json` file with colors. They paint the add-on screens in other colors.

Add-ons are installed from a file (More > Add-ons > Install an add-on from a file). The app shows what the add-on asks for and
installs it only after you say yes.

Add-ons made for Kodi are a separate feature with their own section in the same screen: see [KODI.md](KODI.md).

## What an add-on cannot do

A script runs in its own QuickJS engine inside the app. The engine has no file functions, no program launching, no timers and no
network of its own. The only ways out are the functions of the `evlc` object below, and each of them is checked by the app:

* it only does what the manifest asked for (permissions) and you accepted when installing;
* internet access goes to the hosts of the manifest only, over https, with limits on size, rate and redirects;
* what it draws is a description (JSON) that the app turns into its own plain widgets: no web pages, no overlays, nothing
  over other screens;
* it only runs while its screen is open, with 32 MB of memory, a small stack, a time limit of 30 seconds per call, and at a low
  priority.

Known limits, said plainly:

* The JavaScript library in this build (quickjs-kt 1.0.5) has no way to interrupt a script that is stuck in an endless loop
  without calling anything. The app cuts such an add-on off (no more calls, no more answers, you are told), but the script's thread
  keeps spinning at the lowest priority until the app is closed. Newer library versions can interrupt scripts but need a newer
  Kotlin than this project uses.
* A theme pack colors the add-on screens only. The rest of the app keeps its own theme.
* Turning the phone (or anything else that recreates the screen) starts the script again. Keep what matters in `evlc.storage`.

## The package

A script add-on is a zip file (any name, for example `hello.evlcaddon`) with these files at the top level (no folders):

```
manifest.json     what the add-on is and what it asks for
main.js           the script (the name can be changed with "main")
```

Only files ending in `.js`, `.json`, `.txt` or `.md` are accepted, with plain names (letters, digits, `.`, `_`, `-`). At most
24 files, 1 MB each, 3 MB for the zip and 4 MB unpacked. `state.json` and `storage.json` are kept by the app and cannot be in a
package. Make a zip with `cd my-addon && zip ../my-addon.evlcaddon manifest.json main.js`.

A theme pack is one `.json` file (no zip) that holds the manifest fields and the colors, see below.

### manifest.json

```json
{
  "id": "example.hello",
  "name": "Hello add-on",
  "version": "1.0.0",
  "author": "Your name",
  "description": "What it does, in a sentence or two.",
  "type": "script",
  "api": 1,
  "main": "main.js",
  "permissions": ["network", "player"],
  "hosts": ["api.example.com", "*.cdn.example.org"]
}
```

| field | rule |
| --- | --- |
| `id` | required, 3 to 64 characters: lower case letters, digits, `.`, `_`, `-`; installing the same id again updates the add-on (what it stored is kept) |
| `name` | required, up to 48 characters |
| `version` | required, up to 24 characters of letters, digits, `.`, `_`, `-`, `+` |
| `description`, `author` | optional, up to 400 and 64 characters |
| `type` | `script` (default) or `theme` |
| `api` | the interface level that the add-on was written for; this app has level 1 and refuses a higher number |
| `main` | the file with the script (`.js`, default `main.js`) or the colors (`.json`, default `theme.json`) |
| `permissions` | a list with `network` and/or `player`; a theme pack cannot ask for any |
| `hosts` | up to 10 host names that `evlc.http.get` may reach; `*.example.com` stands for every sub domain (not for `example.com` itself); needed with `network`, not allowed without it |

## The script

The script is plain JavaScript (ES2020 as far as QuickJS supports it). It runs once when the screen is opened; then the app calls
two functions if they exist:

```js
function onStart() { }                // after the script was loaded
function onAction(id, payload) { }    // the user used a button, a list entry or a switch
```

Both may be `async`. Only one call runs at a time; a call that takes longer than 30 seconds cuts the add-on off. There are no
timers (`setTimeout` does not exist): the screen changes when the user does something, or when an awaited request returns.

### The evlc object

| | |
| --- | --- |
| `evlc.apiLevel` | 1 |
| `evlc.addon` | `{ id, version }` of this add-on |
| `evlc.log(...)` | writes to the log of the add-on (the link at the bottom of its screen) and to logcat; `console.log` does the same |
| `evlc.storage.get(key)` | the text stored under `key`, or `null` |
| `evlc.storage.set(key, text)` | stores text (keys: up to 64 characters of letters, digits, `.`, `_`, `:`, `-`; values up to 16 KB; up to 200 keys; 128 KB in all); throws when refused |
| `evlc.storage.remove(key)` | |
| `evlc.ui.render(screen)` | draws a screen (see below); throws with the reason when the description is not valid, the old screen stays |
| `evlc.ui.toast(text)` | a short message (5 in 10 seconds at most) |
| `evlc.http.get(url, { headers })` | `await` it. Needs the `network` permission. Returns `{ status, ok, body, truncated, url }`; throws when the request is refused or fails |
| `evlc.player.play(url)` | starts playing an `http`, `https` or `rtsp` address. Needs the `player` permission (5 in 10 seconds at most) |

`evlc.http.get` rules: https only, standard port, no user name in the address, the host (also after a redirect, 3 at most) must be in
`hosts`, hosts that lead to the phone itself or to a private network are refused, answers are cut at 1 MB (`truncated` is
`true`), 10 seconds in all, 30 requests a minute, 3 at the same time. No cookies. Headers are limited to 8 plain ones
(`Accept`, `Authorization` and the like; `Host`, `Cookie`, `User-Agent`, `Content-Length` and similar are ignored). The text of
the body is UTF-8; use `JSON.parse(response.body)` for JSON.

### Screens

A screen is a JSON-able object. The app builds its own widgets from it; there is no HTML, no CSS, no script in a screen.

```js
evlc.ui.render({
  type: "column",
  children: [
    { type: "text", style: "title", text: "Hello" },
    { type: "input", id: "name", hint: "Your name", value: "" },
    { type: "button", id: "save", text: "Save" }
  ]
});
```

| type | fields |
| --- | --- |
| `column` | `children`: elements below each other |
| `row` | `children`: elements next to each other, sharing the width equally |
| `text` | `text`, `style`: `title`, `subtitle`, `body` (default) or `caption` |
| `button` | `id`, `text` |
| `input` | `id`, `hint`, `value` (the text it starts with), `multiline` (`true` or `false`) |
| `switch` | `id`, `text`, `checked` |
| `list` | `items`: a list of `{ id, title, subtitle }`; tapping one sends its `id` |
| `divider` | |
| `spacer` | `size`: `small`, `medium` (default) or `large` |
| `progress` | `value` from 0 to 1; without it a bar that only moves |

Limits: 256 KB of JSON, 8 levels deep, 600 elements, 300 list entries, text up to 2000 characters (cut, not refused), button and
label texts up to 200. Every `id` is 1 to 64 characters of letters, digits, `.`, `_`, `:`, `-` and must be unique on the screen.
A description with anything that is not understood is refused as a whole.

`onAction(id, payload)` gets the `id` of the element that was used and a payload:

```js
{ inputs: { name: "what is typed in the field with id name", ... }, checked: true /* only for a switch */ }
```

Text that the user typed in a field is kept when the script draws the screen again, unless the script changed the `value` of
that field.

## Theme packs

One `.json` file; the manifest fields and a `colors` object, each color written as `#RRGGBB` or `#AARRGGBB`:

```json
{
  "id": "example.dark-blue",
  "name": "Dark blue",
  "version": "1.0.0",
  "type": "theme",
  "colors": {
    "background": "#0B1F33",
    "surface": "#13304D",
    "primary": "#4FC3F7",
    "onPrimary": "#06202F",
    "text": "#EAF4FB",
    "textSecondary": "#9DB7CC",
    "divider": "#2A4A68"
  }
}
```

Colors that are left out follow the theme of the app. A pack cannot make text unreadable: when `text`, `textSecondary` or
`onPrimary` do not stand out enough from their background (contrast below 3) the color of the app is used instead. Choose the pack
in More > Add-ons (Use this theme).

## Examples

* [`examples/hello`](examples/hello): no permissions; an input, buttons, a counter and `evlc.storage`.
* [`examples/latest-release`](examples/latest-release): needs `network` for `api.github.com`; shows the latest E-VLC release.
* [`examples/dark-blue.json`](examples/dark-blue.json): a theme pack.

## Where things are in the code

`application/vlc-android/src/org/videolan/vlc/addons/` holds the rules and the engine (`AddonManifest.kt`, `AddonPackage.kt`,
`AddonManager.kt`, `AddonStorage.kt`, `AddonHttp.kt`, `AddonUiTree.kt`, `AddonThemeResolver.kt`, `QuickJsSandbox.kt`) and
`.../gui/addons/` the two screens (`PluginsFragment.kt`, `AddonHostFragment.kt`) and the view builder (`AddonUiRenderer.kt`).
