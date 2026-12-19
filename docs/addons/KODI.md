# Kodi add-ons in E-VLC

E-VLC can import, list and manage add-ons made for Kodi. They live apart from the add-ons of E-VLC itself (a folder of their own, a
list of their own, rules of their own), so one kind can never overwrite or confuse the other.

**This version does not run Kodi add-ons.** It imports them, keeps them, and tells you what each one needs. Running an add-on
(its Python code) is planned for a later version, and will be announced when it exists. Nothing is downloaded and nothing runs in
the background: the Kodi section only does something when you ask it to.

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

Files that are only for development (`.git`, `__pycache__`, screenshots, `.db`) are left out. An archive whose top has only a link
to another `addon.xml` (as the repository of some add-ons does) is read through the folder that the add-on really lives in.

| Limit | Value |
|---|---|
| Archive | 1 GB |
| One file | 1 GB |
| All files unpacked | 2 GB |
| Files in an archive | 20,000 |
| Add-ons in an archive | 64 |
| Folder depth | 10 |
| Free space kept for the phone | 256 MB before starting, 64 MB while writing |

## Where things are kept

Inside the private files of the app, never in a folder that other apps can read:

```
files/kodi/addons/<id>/    the files of each add-on
files/kodi/data/<id>/      what the add-on stores itself (kept when it is updated, deleted when it is removed)
files/kodi/staging/        archives and unpacked files that wait for your answer (cleaned up when the screen opens)
files/kodi/index.json      the list: where each add-on came from, its version, whether it is on, what it needs
```

An import works in `staging/` and moves the finished folders into place in one step. If anything fails, the old version is put back
and nothing half-written is left.

## Removing

More > Add-ons > Kodi add-ons > the add-on > **Remove**. Its files and everything it stored are deleted. Add-ons that needed it stay
installed and wait for it.

## Only import add-ons from people you trust

An add-on is a lot of code and data written by someone else. This version does not run it, but a later version will.
