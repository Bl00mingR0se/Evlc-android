# EVLC: add-on engine, Kodi shim: the xbmcdrm module. There is no DRM in the engine: libvlc plays what it can play without it.
from evlc_kodi import core


class CryptoSession:
    def __init__(self, *args, **kwargs):
        raise core.UnsupportedFeature("DRM (xbmcdrm)")


def getFromRuntimeDict(*args, **kwargs):
    return None
