import argparse
import struct
from zipfile import ZipFile


REQUIRED_CLASSES = {
    b"Llocal/codex/remote/PairingScannerActivity;",
    b"Lcom/journeyapps/barcodescanner/CaptureManager;",
    b"Landroidx/core/content/ContextCompat;",
    b"Landroidx/core/app/ActivityCompat;",
}


def defined_classes(dex):
    def u32(offset):
        return struct.unpack_from("<I", dex, offset)[0]

    strings, types = u32(60), u32(68)
    class_count, class_table = u32(96), u32(100)
    for index in range(class_count):
        class_type = u32(class_table + 32 * index)
        type_name = u32(types + 4 * class_type)
        offset = u32(strings + 4 * type_name)
        while dex[offset] & 128:
            offset += 1
        offset += 1
        yield dex[offset:dex.index(b"\0", offset)]


def main():
    parser = argparse.ArgumentParser(description="Verify the scanner's runtime classes in a built APK.")
    parser.add_argument("apk")
    args = parser.parse_args()
    with ZipFile(args.apk) as apk:
        defined = set()
        for name in apk.namelist():
            if name.endswith(".dex"):
                defined.update(defined_classes(apk.read(name)))

    missing = REQUIRED_CLASSES - defined
    if missing:
        parser.exit(1, "Missing scanner classes: " + ", ".join(c.decode() for c in sorted(missing)) + "\n")
    print("Scanner activity and AndroidX permission classes are defined in the APK.")


if __name__ == "__main__":
    main()
