# EVLC: add-on engine, Kodi shim: the xbmcvfs module. Files only inside what the add-on may reach: its own files and those of the
# add-ons it works with (reading), its data folder, the temporary folder and its home folder (reading and writing). Anything else
# is refused here (the files of the engine app that belong to no add-on are not reachable, whatever the path says).
import os
import shutil

from evlc_kodi import core


def _read(path):
    try:
        return core.allowed_path(core.current(), path, False)
    except PermissionError as e:
        core.current().log(2, "xbmcvfs: " + str(e))
        return None


def _write(path):
    try:
        return core.allowed_path(core.current(), path, True)
    except PermissionError as e:
        core.current().log(2, "xbmcvfs: " + str(e))
        return None


def translatePath(path):
    real = core.allowed_path(core.current(), path, False)
    if core.text_of(path).endswith("/") and not real.endswith(os.sep):
        real += os.sep       # Kodi keeps the slash at the end: add-ons write translatePath(...) + "name"
    return real


def exists(path):
    p = _read(path)
    return bool(p) and os.path.exists(p)


def mkdir(path):
    p = _write(path)
    try:
        if p:
            os.mkdir(p)
            return True
    except OSError:
        pass
    return False


def mkdirs(path):
    p = _write(path)
    try:
        if p:
            os.makedirs(p, exist_ok=True)
            return True
    except OSError:
        pass
    return False


def delete(file):
    p = _write(file)
    try:
        if p:
            os.remove(p)
            return True
    except OSError:
        pass
    return False


def rmdir(path, force=False):
    p = _write(path)
    try:
        if p:
            if force:
                shutil.rmtree(p)
            else:
                os.rmdir(p)
            return True
    except OSError:
        pass
    return False


def listdir(path):
    p = _read(path)
    dirs, files = [], []
    try:
        if p:
            names = sorted(os.listdir(p))
            if core.is_addons_root(core.current(), p):
                names = [n for n in names if n in core.current().addons]    # EVLC: only the add-ons of this run show in the folder of the add-ons
            for name in names:
                (dirs if os.path.isdir(os.path.join(p, name)) else files).append(name)
    except OSError:
        pass
    return dirs, files


def copy(source, destination):
    s, d = _read(source), _write(destination)
    try:
        if s and d:
            shutil.copyfile(s, d)
            return True
    except OSError:
        pass
    return False


def rename(file, newFileName):
    s, d = _write(file), _write(newFileName)
    try:
        if s and d:
            os.replace(s, d)
            return True
    except OSError:
        pass
    return False


class Stat:
    def __init__(self, path):
        p = _read(path)
        self._st = os.stat(p) if p else None

    def st_size(self):
        return self._st.st_size if self._st else 0

    def st_mtime(self):
        return int(self._st.st_mtime) if self._st else 0

    def st_mode(self):
        return self._st.st_mode if self._st else 0


class File:
    def __init__(self, filepath, mode="r"):
        self._f = None
        binary = "b" in mode
        write = any(c in mode for c in "wax+")
        p = _write(filepath) if write else _read(filepath)
        if p:
            try:
                self._f = open(p, mode if binary else mode + "b")
            except OSError:
                self._f = None

    def read(self, numBytes=0):
        if self._f is None:
            return ""
        data = self._f.read(numBytes) if numBytes else self._f.read()
        return data.decode("utf-8", "replace")

    def readBytes(self, numBytes=0):
        if self._f is None:
            return bytearray()
        return bytearray(self._f.read(numBytes) if numBytes else self._f.read())

    def write(self, buffer):
        if self._f is None:
            return False
        self._f.write(buffer if isinstance(buffer, (bytes, bytearray)) else core.text_of(buffer).encode("utf-8"))
        return True

    def size(self):
        return os.fstat(self._f.fileno()).st_size if self._f is not None else 0

    def seek(self, seekBytes, iWhence=0):
        return self._f.seek(seekBytes, iWhence) if self._f is not None else -1

    def tell(self):
        return self._f.tell() if self._f is not None else -1

    def close(self):
        if self._f is not None:
            self._f.close()
            self._f = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
        return False
