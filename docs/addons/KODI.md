# Kodi add-ons in E-VLC

E-VLC can import, list and manage add-ons made for Kodi. They live apart from the add-ons of E-VLC itself (a folder of their own, a
list of their own, rules of their own), so one kind can never overwrite or confuse the other.

**This version does not run Kodi add-ons.** It imports them, keeps them, and tells you what each one needs. Running an add-on
(its Python code) is planned for a later version, and will be announced when it exists. Nothing runs in the background, and
nothing goes to the network by itself: the Kodi section only does something when you tap a button, and the only button that uses
the network is **Import from GitHub** (below).

## Turning it on

More > Add-ons > Kodi add-ons > **Use Kodi add-ons**. It is off until you turn it on. Turning it off hides the section; the add-ons
that are installed stay where they are.

## Importing a file

1. Make sure the file's name ends in **`.kodi`**. A `.kodi` file is a normal zip file: if you have an add-on as `something.zip`,
   rename it to `something.kodi`. (A file with any other name goes to the standard add-on installer, which will refuse a Kodi
   add-on. Nothing is ever passed from one side to the other.)
2. More > Add-ons > Kodi add-ons > **Import a Kodi add-on (.kodi file)** and pick the file.
3. A bar shows the copying, the check and the unpacking. **Cancel** stops it and keeps nothing. Keep E-VLC open and the screen on
   while a big add-on is imported (it takes a few minutes).
4. E-VLC then asks whether to import it, and says what is in the file: each add-on with its version and size, whether it is new, an
   update (what it stored is kept), the same version, or an older one, and how it stands with what it needs (see below).

## Importing from GitHub

Many Kodi add-ons are published on GitHub. **Import from GitHub** takes one from there without a file manager, in four steps, each
one a tap of yours:

1. **The address.** Type `owner/repo`, or paste a link to a repository, to a branch or tag (`.../tree/main`), to the releases, to
   one release (`.../releases/tag/v1.2.0`) or to one file of a release (`.../releases/download/v1.2.0/name.kodi`). A wrong
   address is told in the box, and nothing has gone to the network yet.
2. **What GitHub has.** E-VLC asks GitHub (a few small requests, with **Cancel**). A repository's newest release with one `.kodi`
   file is that file; with several `.kodi` files you pick one; with only `.zip` files you pick one, or the source code of the
   release; with no files the source code of the release (or of the main branch, when there is no release) is used.
3. **The question.** Before one byte is downloaded you are shown the repository, the release, the file and its **size** (or that it
   is not known until it arrives, and that it is stopped if it goes over 1 GB), a warning when you are on mobile data or another
   metered connection, and "Only import add-ons from people that you trust".
4. **The download.** The same bar as for a file from the phone (**Cancel** stops it and keeps nothing), then the same question
   "import it?" that says what is in the file. **Nothing is installed by the download.**

What the importer does and does not do:

* It talks to GitHub's own hosts only: `github.com`, `api.github.com`, `codeload.github.com`, `objects.githubusercontent.com` and
  `release-assets.githubusercontent.com`, over https on the usual port, without a user name in the address. Every address, the
  first one and each redirect (at most four), is checked again; a redirect to anywhere else stops the import and tells which host
  was refused. An address that points to the phone's own network or to a private one is refused as well.
* The size that a server says is not trusted. The bytes are counted as they arrive, and the import stops at 1 GB, when the phone
  is running out of room, or when you tap Cancel. A download is written only to the staging folder of the Kodi area, and removed if
  anything goes wrong.
* Nothing is logged, and no add-on code is run: the file goes through the same checks as a file from the phone (see below).
* A repository that is private, or that does not exist, looks the same to GitHub; the message says so.

**The limit of GitHub.** Without a token GitHub answers about 60 requests an hour from one connection (every import uses a few);
with a token about 5,000. If you reach the limit the message says in how many minutes GitHub answers again. A token is optional:
**GitHub token (optional)** under the button takes one. Make it in GitHub (Settings > Developer settings > Personal access tokens)
and give it no permissions at all; it only has to say who is asking. E-VLC keeps it encrypted with a key of the Android key store,
sends it to `api.github.com` only (never to a redirect target, never to another host), never shows it again, and never writes it in
a message or a log. **Remove** deletes it.

## Big add-ons, and add-ons in pieces

An add-on can be big (up to 1 GB as one file) or split into several add-ons that need each other: the add-on itself, and the
modules (`script.module.*`) and helpers that it asks for. A file can hold one add-on or several, and you can import the pieces in
**any order**. An add-on always installs. If something it needs is not there yet, it waits, and starts to have everything as soon
as the last piece arrives.

The question "import it?" and the result tell you which way it went:

* **It comes with what it needs**: the pieces were in the same file.
* **What it needs is installed already**: you imported the modules first ("dependencies first").
* **It waits until the rest is there**: you imported the add-on first. The list under it says what to do, deepest first: *Install*
  a module (with the version that it asks for), *Update* one that is too old, *Turn on* one that is turned off.
* When a module comes after the add-on that needs it, the result says which add-ons it **unlocked**, and which ones still wait and
  for what.
* Removing or turning off a module tells you first which add-ons need it and will wait.

Kodi's own parts (`xbmc.python`, `xbmc.gui`, `kodi.*` and the like) are provided by the app: they never have to be installed.
Parts that an add-on marks as optional never make it wait.

## What is checked

Every file is checked before anything is kept:

* the names of the files in the archive (no `..`, no absolute paths, no backslashes, no control characters, nothing that would
  end up outside the add-on's own folder);
* the size of the archive, the number of files, the size of each file and of all of them together, and how much the archive
  grows when it is unpacked (a small archive that unpacks to a huge amount is refused) - all counted while reading, not taken
  from what the archive says about itself;
* the free space of the phone, before the copy, before the unpacking, and again every few megabytes while files are written: if
  the phone runs out of room the import stops and removes what it wrote;
* programs: files such as `.so`, `.dll`, `.exe`, `.apk`, `.jar` and files that start like one are refused, whatever their name;
* `addon.xml`: strict, no DOCTYPE or entities, and the add-on's main file has to be in the archive.

The checks are the same for a file from the phone and for a download from GitHub: the download is only a different way to get the
same bytes into the staging folder.

Files that are only for development (`.git`, `__pycache__`, screenshots, `.db`) are left out. An archive whose top has only a link
to another `addon.xml` (as the repository of some add-ons does) is read through the folder that the add-on really lives in.

| Limit | Value |
|---|---|
| Archive | 1 GB |
| One file | 1 GB |
| All files unpacked | 2 GB |
| Files in an archive | 100,000 |
| Add-ons in an archive | 256 |
| Folder depth | 16 |
| What one add-on may save for itself | 2 GB |
| Free space kept for the phone | 256 MB before starting, 64 MB while writing |

The limits are wide on purpose: some installers unpack a whole Kodi set-up (more than 1 GB, with many thousands of files).

## Where things are kept

Inside the private files of the app, never in a folder that other apps can read:

```
files/kodi/addons/<id>/    the files of each add-on
files/kodi/data/<id>/      what the add-on stores itself, up to 2 GB (kept when it is updated, deleted when it is removed)
files/kodi/staging/        archives and unpacked files that wait for your answer (cleaned up when the screen opens)
files/kodi/index.json      the list: where each add-on came from, its version, whether it is on, what it needs
```

An import works in `staging/` and moves the finished folders into place in one step. If anything fails, the old version is put back
and nothing half-written is left.

## Details

Each add-on has a **Details** button next to **Remove**. It opens a window that shows, read from the files of the add-on (nothing
of it is run, and nothing is changed by looking):

* **Languages**: the languages that the add-on has texts for (`resources/language`), the one that is shown for this phone, and how
  many texts that gives.
* **Settings**: how many settings and categories its settings page has (`resources/settings.xml`), how many were left out because
  they could not be used, and how many values you have saved. A settings page in the old form of Kodi 17 and before is said to be
  so; E-VLC does not read that form yet.
* **Skin colours**: the colours that follow from the add-on's skin, as little squares with their names (background, panels,
  highlight, text, dimmer text, lines) and whether the skin is dark or light. They come from the skin files as text only. Only the
  colours that the skin really shows are listed. They are meant for the screens of that add-on alone, never for the rest of E-VLC.
* **Storage**: how much room the add-on takes, and how much it saved for itself, out of the 2 GB that each add-on may keep. A count
  that had to stop early (very many files) says so.

Two buttons tidy up what the add-on saved, each after a question, and each only when there is something to delete:

* **Clear saved data** deletes everything in the add-on's data folder except its settings. The add-on itself is not touched.
* **Reset settings** deletes the saved settings (and the copy of a damaged settings file, if one was kept), so every setting goes
  back to what the add-on starts with. Other saved data stays.

Neither button ever follows a link out of the data folder.

## Removing

More > Add-ons > Kodi add-ons > the add-on > **Remove**. Its files and everything it stored are deleted. Add-ons that needed it stay
installed and wait for it.

## Only import add-ons from people you trust

An add-on is a lot of code and data written by someone else. This version does not run it, but a later version will.
