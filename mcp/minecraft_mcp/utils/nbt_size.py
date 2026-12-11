"""Read the `size` of a structure NBT file (gzipped or raw) without loading its blocks.

Used to turn a footprint corner into the placement origin for rotated placements (`anchor="corner"`).
"""

from __future__ import annotations

import gzip
import struct

_END, _BYTE, _SHORT, _INT, _LONG, _FLOAT, _DOUBLE = 0, 1, 2, 3, 4, 5, 6
_BYTE_ARRAY, _STRING, _LIST, _COMPOUND, _INT_ARRAY, _LONG_ARRAY = 7, 8, 9, 10, 11, 12
_FIXED = {_BYTE: 1, _SHORT: 2, _INT: 4, _LONG: 8, _FLOAT: 4, _DOUBLE: 8}
_ARRAYS = {_BYTE_ARRAY: 1, _INT_ARRAY: 4, _LONG_ARRAY: 8}


class NbtSizeError(ValueError):
    pass


class _Reader:
    def __init__(self, data: bytes):
        self.data, self.pos = data, 0

    def take(self, n: int) -> bytes:
        if n < 0 or self.pos + n > len(self.data):
            raise NbtSizeError("truncated NBT")
        chunk = self.data[self.pos:self.pos + n]
        self.pos += n
        return chunk

    def unpack(self, fmt: str) -> int:
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def string(self) -> str:
        return self.take(self.unpack(">H")).decode("utf-8", errors="replace")

    def skip(self, tag: int) -> None:
        if tag in _FIXED:
            self.take(_FIXED[tag])
        elif tag in _ARRAYS:
            self.take(self.unpack(">i") * _ARRAYS[tag])
        elif tag == _STRING:
            self.take(self.unpack(">H"))
        elif tag == _LIST:
            item, count = self.unpack(">B"), self.unpack(">i")
            for _ in range(max(count, 0)):
                self.skip(item)
        elif tag == _COMPOUND:
            while (child := self.unpack(">B")) != _END:
                self.string()
                self.skip(child)
        else:
            raise NbtSizeError(f"unknown NBT tag {tag}")


def structure_size(nbt: bytes) -> tuple[int, int, int]:
    """The (x, y, z) size of a structure template, as the mod reads it."""
    data = gzip.decompress(nbt) if nbt[:2] == b"\x1f\x8b" else nbt
    reader = _Reader(data)
    if reader.unpack(">B") != _COMPOUND:
        raise NbtSizeError("structure NBT does not start with a compound")
    reader.string()
    while (tag := reader.unpack(">B")) != _END:
        name = reader.string()
        if name == "size" and tag == _LIST:
            item, count = reader.unpack(">B"), reader.unpack(">i")
            if item != _INT or count != 3:
                raise NbtSizeError("structure size is not a list of three ints")
            size = tuple(reader.unpack(">i") for _ in range(3))
            if min(size) < 1:
                raise NbtSizeError(f"structure size {size} is empty")
            return size  # type: ignore[return-value]
        reader.skip(tag)
    raise NbtSizeError("structure NBT has no size")
