"""Reference implementation (and test mirror) of the E-VLC tag editor engine: MP3 (ID3v2.3 / 2.4) and FLAC (Vorbis comments).
Each function has a Kotlin twin with the same name in org.videolan.vlc.tags."""
import re

MAX_HEAD = 16 * 1024 * 1024        # biggest tag area that is read into memory
ID3_PAD_NEW = 2048                 # padding added when a tag has to grow
FLAC_PAD_NEW = 4096
MAX_TEXT = 255
FIELDS = ("title", "artist", "album", "genre", "year")


class TagError(Exception):
    def __init__(self, code, detail=""):
        super().__init__(code + (": " + detail if detail else ""))
        self.code = code


class Mem:
    """A storage held in memory (the Kotlin side reads and writes a file through channels)"""
    def __init__(self, data):
        self.data = bytearray(data)

    def size(self):
        return len(self.data)

    def read_at(self, pos, n):
        return bytes(self.data[pos:pos + n])

    def write_at(self, pos, b):
        end = pos + len(b)
        if end > len(self.data):
            self.data.extend(b"\0" * (end - len(self.data)))
        self.data[pos:end] = b

    def truncate(self, n):
        del self.data[n:]


# ---- helpers ----------------------------------------------------------------------------------------------------------

def clean_text(value):
    """Control characters become spaces, the text is trimmed and cut at MAX_TEXT characters"""
    out = "".join(" " if (ord(c) < 32 or ord(c) == 127) else c for c in value).strip()
    return out[:MAX_TEXT].strip()


def valid_year(value):
    return value == "" or re.fullmatch(r"[0-9]{4}", value) is not None


def synchsafe_read(b, off):
    n = 0
    for i in range(4):
        v = b[off + i]
        if v & 0x80:
            raise TagError("BAD_TAG", "size is not synchsafe")
        n = (n << 7) | v
    return n


def synchsafe_write(n):
    if n < 0 or n >= (1 << 28):
        raise TagError("TOO_BIG")
    return bytes([(n >> 21) & 0x7F, (n >> 14) & 0x7F, (n >> 7) & 0x7F, n & 0x7F])


def is_mpeg_sync(b):
    return len(b) >= 2 and b[0] == 0xFF and (b[1] & 0xE0) == 0xE0 and ((b[1] >> 1) & 3) != 0 and (b[1] & 0x18) != 0x08


def id3_total_length(head):
    """Length of the ID3v2 tag at the start of head (header included), or raises"""
    if len(head) < 10 or head[:3] != b"ID3":
        raise TagError("BAD_TAG")
    if head[3] not in (3, 4):
        raise TagError("UNSUPPORTED_TAG", "ID3v2." + str(head[3]))
    flags = head[5]
    if flags & 0x80:
        raise TagError("UNSUPPORTED_TAG", "unsynchronisation")
    if flags & 0x40:
        raise TagError("UNSUPPORTED_TAG", "extended header")
    if head[3] == 4 and (flags & 0x10):
        raise TagError("UNSUPPORTED_TAG", "footer")
    return 10 + synchsafe_read(head, 6)


# ---- format detection ---------------------------------------------------------------------------------------------------

NOT_MP3_AFTER_TAG = (b"fLaC", b"OggS", b"RIFF", b"wvpk", b"MPCK", b"MAC ", b"FORM")


def detect(storage):
    """'MP3', 'FLAC' or 'OTHER'"""
    head = storage.read_at(0, 16)
    if head[:3] == b"ID3":
        try:
            total = id3_total_length(head)
        except TagError as e:
            if e.code == "UNSUPPORTED_TAG":
                return "MP3"          # an ID3 tag that cannot be edited, the caller finds out when it opens it
            return "OTHER"
        after = storage.read_at(total, 12)
        if after[:4] == b"fLaC":
            return "FLAC"
        if after[:4] in NOT_MP3_AFTER_TAG or after[4:8] == b"ftyp":
            return "OTHER"
        if len(after) >= 2 and after[0] == 0xFF and (after[1] & 0xF6) == 0xF0:   # ADTS (layer bits are 00)
            return "OTHER"
        return "MP3"
    if head[:4] == b"fLaC":
        return "FLAC"
    if is_mpeg_sync(head[:2]):
        return "MP3"
    return "OTHER"


# ---- ID3v2 --------------------------------------------------------------------------------------------------------------

class Id3Tag:
    def __init__(self, version, flags, total, frames):
        self.version, self.flags, self.total, self.frames = version, flags, total, frames   # frames: list of (id, whole frame bytes)


def id3_parse(storage):
    """The ID3v2 tag at the start of the storage, or None when there is none"""
    head = storage.read_at(0, 10)
    if head[:3] != b"ID3":
        return None
    total = id3_total_length(head)
    if total > MAX_HEAD or total > storage.size():
        raise TagError("BAD_TAG", "tag size")
    buf = storage.read_at(0, total)
    version, flags = buf[3], buf[5]
    frames = []
    pos = 10
    while pos + 10 <= total:
        if buf[pos] == 0:
            break
        fid = buf[pos:pos + 4]
        if re.fullmatch(rb"[A-Z0-9]{4}", fid) is None:
            raise TagError("BAD_TAG", "frame id")
        size = int.from_bytes(buf[pos + 4:pos + 8], "big") if version == 3 else synchsafe_read(buf, pos + 4)
        end = pos + 10 + size
        if end > total:
            raise TagError("BAD_TAG", "frame size")
        frames.append((fid.decode("ascii"), buf[pos:end]))
        pos = end
    return Id3Tag(version, flags, total, frames)


def id3_text_frame(frame_id, text, version):
    if version == 4:
        body = b"\x03" + text.encode("utf-8")
    elif all(ord(c) <= 0xFF for c in text):
        body = b"\x00" + text.encode("latin-1")
    else:
        body = b"\x01\xff\xfe" + text.encode("utf-16-le")
    size = len(body).to_bytes(4, "big") if version == 3 else synchsafe_write(len(body))
    return frame_id.encode("ascii") + size + b"\x00\x00" + body


def id3_decode(body):
    if not body:
        return ""
    enc, data = body[0], body[1:]
    if enc == 0:
        s = data.decode("latin-1")
    elif enc == 1:
        s = data.decode("utf-16") if data[:2] in (b"\xff\xfe", b"\xfe\xff") else data.decode("utf-16-le")
    elif enc == 2:
        s = data.decode("utf-16-be")
    else:
        s = data.decode("utf-8", "replace")
    return s.split("\0")[0]


ID3_IDS = {"title": ("TIT2",), "artist": ("TPE1",), "album": ("TALB",), "genre": ("TCON",), "year": ("TYER", "TDRC")}


def id3_read_fields(tag):
    out = dict.fromkeys(FIELDS, None)
    for fid, raw in tag.frames:
        for field, ids in ID3_IDS.items():
            if fid in ids and out[field] is None:
                out[field] = id3_decode(raw[10:])
    if out["year"] is not None:
        out["year"] = out["year"][:4]
    return out


def id3_plan(storage, edit):
    """edit: dict field -> text (only the fields to change; '' removes). Returns (start, end, new bytes)"""
    tag = id3_parse(storage)
    if tag is None:
        version, flags, old_total, frames = 3, 0, 0, []
    else:
        version, flags, old_total, frames = tag.version, tag.flags, tag.total, list(tag.frames)
    for field in FIELDS:
        if field not in edit:
            continue
        ids = ID3_IDS[field]
        frames = [f for f in frames if f[0] not in ids]
        value = edit[field]
        if value != "":
            fid = ids[0] if field != "year" else ("TYER" if version == 3 else "TDRC")
            frames.append((fid, id3_text_frame(fid, value, version)))
    body = b"".join(f[1] for f in frames)
    if old_total > 0 and len(body) <= old_total - 10:
        size = old_total - 10
    else:
        size = len(body) + ID3_PAD_NEW
    new = b"ID3" + bytes([version, 0, flags]) + synchsafe_write(size) + body + b"\0" * (size - len(body))
    return 0, old_total, new


# ---- FLAC ---------------------------------------------------------------------------------------------------------------

class FlacBlocks:
    def __init__(self, blocks_start, blocks_end, blocks):
        self.start, self.end, self.blocks = blocks_start, blocks_end, blocks     # blocks: list of (type, body bytes)


def flac_parse(storage):
    head = storage.read_at(0, 10)
    prefix = 0
    if head[:3] == b"ID3":
        prefix = id3_total_length(head)
    if storage.read_at(prefix, 4) != b"fLaC":
        raise TagError("BAD_TAG", "no fLaC marker")
    pos = prefix + 4
    start = pos
    blocks = []
    while True:
        h = storage.read_at(pos, 4)
        if len(h) < 4:
            raise TagError("BAD_TAG", "blocks end")
        last = (h[0] & 0x80) != 0
        btype = h[0] & 0x7F
        length = int.from_bytes(h[1:4], "big")
        if btype == 127 or pos + 4 + length > storage.size() or (pos + 4 + length - start) > MAX_HEAD:
            raise TagError("BAD_TAG", "block")
        blocks.append((btype, storage.read_at(pos + 4, length)))
        pos += 4 + length
        if last:
            break
    if not blocks or blocks[0][0] != 0:
        raise TagError("BAD_TAG", "no stream info")
    return FlacBlocks(start, pos, blocks)


def vorbis_parse(body):
    """(vendor bytes, list of 'KEY=value' byte strings)"""
    if len(body) < 8:
        raise TagError("BAD_TAG", "comment block")
    vlen = int.from_bytes(body[0:4], "little")
    if 4 + vlen + 4 > len(body):
        raise TagError("BAD_TAG", "vendor")
    vendor = body[4:4 + vlen]
    count = int.from_bytes(body[4 + vlen:8 + vlen], "little")
    pos = 8 + vlen
    comments = []
    for _ in range(count):
        if pos + 4 > len(body):
            raise TagError("BAD_TAG", "comment")
        n = int.from_bytes(body[pos:pos + 4], "little")
        if pos + 4 + n > len(body):
            raise TagError("BAD_TAG", "comment length")
        comments.append(body[pos + 4:pos + 4 + n])
        pos += 4 + n
    return vendor, comments


def vorbis_build(vendor, comments):
    out = len(vendor).to_bytes(4, "little") + vendor + len(comments).to_bytes(4, "little")
    for c in comments:
        out += len(c).to_bytes(4, "little") + c
    return out


FLAC_KEYS = {"title": ("TITLE",), "artist": ("ARTIST",), "album": ("ALBUM",), "genre": ("GENRE",), "year": ("DATE", "YEAR")}


def comment_key(c):
    i = c.find(b"=")
    return (c[:i] if i >= 0 else c).decode("ascii", "replace").upper()


def flac_read_fields(fb):
    out = dict.fromkeys(FIELDS, None)
    for btype, body in fb.blocks:
        if btype == 4:
            _, comments = vorbis_parse(body)
            for c in comments:
                key = comment_key(c)
                for field, keys in FLAC_KEYS.items():
                    if key in keys and out[field] is None and b"=" in c:
                        out[field] = c[c.find(b"=") + 1:].decode("utf-8", "replace")
    if out["year"] is not None:
        out["year"] = out["year"][:4]
    return out


def flac_plan(storage, edit):
    fb = flac_parse(storage)
    old_len = fb.end - fb.start
    kept = []
    seen_comment = False
    for btype, body in fb.blocks:
        if btype == 1:
            continue                      # padding is rebuilt below
        if btype == 4:
            if seen_comment:
                continue                  # a second comment block is not allowed, keep the first
            seen_comment = True
            vendor, comments = vorbis_parse(body)
            for field in FIELDS:
                if field not in edit:
                    continue
                keys = FLAC_KEYS[field]
                comments = [c for c in comments if comment_key(c) not in keys]
                if edit[field] != "":
                    key = keys[0]
                    comments.append((key + "=" + edit[field]).encode("utf-8"))
            body = vorbis_build(vendor, comments)
            if len(body) >= (1 << 24):
                raise TagError("TOO_BIG")
        kept.append((btype, body))
    if not seen_comment:
        comments = []
        for field in FIELDS:
            if field in edit and edit[field] != "":
                comments.append((FLAC_KEYS[field][0] + "=" + edit[field]).encode("utf-8"))
        kept.insert(1, (4, vorbis_build(b"E-VLC", comments)))
    core = sum(4 + len(b) for _, b in kept)
    if core == old_len:
        pad = None
    elif core + 4 <= old_len:
        pad = old_len - core - 4
    else:
        pad = FLAC_PAD_NEW
    if core < old_len < core + 4:
        pad = FLAC_PAD_NEW                # a gap of 1 to 3 bytes cannot hold a block header: take the long way
    blocks = list(kept)
    if pad is not None:
        blocks.append((1, b"\0" * pad))
    out = b""
    for i, (btype, body) in enumerate(blocks):
        flag = 0x80 if i == len(blocks) - 1 else 0
        out += bytes([flag | btype]) + len(body).to_bytes(3, "big") + body
    return fb.start, fb.end, out


# ---- the whole edit -----------------------------------------------------------------------------------------------------

def plan_edit(storage, edit):
    kind = detect(storage)
    if kind == "MP3":
        return kind, id3_plan(storage, edit)
    if kind == "FLAC":
        return kind, flac_plan(storage, edit)
    raise TagError("UNSUPPORTED_TYPE")


def apply_plan(storage, plan):
    start, end, new = plan
    if len(new) == end - start:
        storage.write_at(start, new)
        return "in place"
    old = storage.read_at(0, storage.size())
    rebuilt = old[:start] + new + old[end:]
    storage.write_at(0, rebuilt)
    storage.truncate(len(rebuilt))
    return "rewritten"


def read_fields(storage):
    kind = detect(storage)
    if kind == "MP3":
        tag = id3_parse(storage)
        return kind, (id3_read_fields(tag) if tag else dict.fromkeys(FIELDS, None))
    if kind == "FLAC":
        return kind, flac_read_fields(flac_parse(storage))
    return kind, None


def edit_tags(storage, raw_edit):
    """raw_edit: dict field -> text for the fields the user changed. Returns the way it was written"""
    edit = {}
    for field, value in raw_edit.items():
        if field not in FIELDS:
            raise TagError("BAD_FIELD")
        v = clean_text(value)
        if field == "year" and not valid_year(v):
            raise TagError("BAD_YEAR")
        edit[field] = v
    if not edit:
        return "nothing to do"
    kind, plan = plan_edit(storage, edit)
    way = apply_plan(storage, plan)
    kind2, got = read_fields(storage)
    for field, value in edit.items():
        have = got.get(field)
        if (have or "") != value:
            raise TagError("VERIFY_FAILED", field + ": " + repr(have) + " != " + repr(value))
    return way
