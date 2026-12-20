"""A Truly app's .tar.gz and .deb made from its AppImage (2026-12-18).

Run on the Linux runner itself (tools/github/linux_build.yml, copied into
each desktop kernel repo as .github/scripts/appimage_packages.py by
tools/apple/kernel.ps1 Copy-KernelScripts), which then publishes all three
on trulysuite.com; it also runs on Windows. From the AppImage (its files in a
SquashFS image after the AppImage runtime) and a few lines of .deb control
the runner worked out (the Depends from ldd), with nothing unpacked to disk,
every file goes from the AppImage's SquashFS straight into:

  <out.tar.gz>  <top>/...                    the Flutter bundle (program, lib/, data/)
  <out.deb>     /opt/<pkg>/...               the same bundle
                /usr/bin/<pkg> -> /opt/<pkg>/<program>
                /usr/share/applications/<pkg>.desktop   (the AppImage's own)
                /usr/share/icons/hicolor/256x256/apps/<pkg>.png

each file's Linux mode and each link kept.

    python appimage_packages.py <in.AppImage> <in.control> <out.tar.gz> <out.deb> <top folder>

Needs PySquashfsImage and zstandard (pip install --user PySquashfsImage zstandard).
"""
import io
import os
import re
import struct
import sys
import tarfile
import tempfile
import time

from PySquashfsImage import SquashFsImage


def squashfs_offset(path):
    """Where the SquashFS starts: the end of the AppImage runtime (an ELF)."""
    with open(path, 'rb') as f:
        head = f.read(64)
        if head[:4] != b'\x7fELF' or head[4] != 2:
            raise SystemExit(f'{path} is not a 64-bit AppImage')
        e_shoff = struct.unpack_from('<Q', head, 0x28)[0]
        e_shentsize, e_shnum = struct.unpack_from('<HH', head, 0x3A)
        off = e_shoff + e_shentsize * e_shnum
        f.seek(off)
        if f.read(4) == b'hsqs':
            return off
        # Not right after the sections: look for the magic a little further.
        f.seek(0)
        blob = f.read(4 * 1024 * 1024)
        at = blob.find(b'hsqs', off - 4096 if off > 4096 else 0)
        if at < 0:
            raise SystemExit(f'no SquashFS found in {path}')
        return at


def control_fields(path):
    fields, order, last = {}, [], None
    with open(path, encoding='utf-8') as f:
        for line in f.read().splitlines():
            if line.startswith((' ', '\t')) and last:
                fields[last] += '\n' + line
            elif ':' in line:
                k, v = line.split(':', 1)
                last = k.strip()
                fields[last] = v.strip()
                order.append(last)
    return fields, order


def info(name, kind, mode, size=0, link=''):
    t = tarfile.TarInfo(name)
    t.type = kind
    t.mode = mode & 0o7777
    t.size = size
    t.linkname = link
    t.uid = t.gid = 0
    t.uname = t.gname = 'root'
    t.mtime = int(time.time())
    return t


def add_tree(tar, root_dir, prefix):
    """Every entry under root_dir into tar, as prefix/<relative path>."""
    base = root_dir.path.rstrip('/')
    count = size = 0
    for item in root_dir.riter():
        rel = item.path[len(base):].lstrip('/')
        name = prefix + ('/' + rel if rel else '')
        if item.is_dir:
            tar.addfile(info(name, tarfile.DIRTYPE, item.mode or 0o755))
        elif item.is_symlink:
            tar.addfile(info(name, tarfile.SYMTYPE, 0o777, link=item.readlink()))
        elif item.is_file:
            data = item.read_bytes()
            tar.addfile(info(name, tarfile.REGTYPE, item.mode, len(data)), io.BytesIO(data))
            size += len(data)
        else:
            continue
        count += 1
    return count, size


def ar_member(out, name, data):
    out.write(f'{name:<16}{int(time.time()):<12}{0:<6}{0:<6}{"100644":<8}{len(data):<10}`\n'.encode('ascii'))
    out.write(data)
    if len(data) % 2:
        out.write(b'\n')


def main():
    appimage, control, out_tgz, out_deb, top = sys.argv[1:6]
    top = top.strip('/')
    fields, order = control_fields(control)
    pkg = fields['Package']
    image = SquashFsImage.from_file(appimage, offset=squashfs_offset(appimage))
    try:
        root = image.root
        bundle = root.select(f'usr/lib/{pkg}')
        if bundle is None or not bundle.is_dir:
            raise SystemExit(f'no usr/lib/{pkg} in {appimage}')
        apprun = root.select('AppRun').read_bytes().decode('utf-8', 'replace')
        m = re.search(r'usr/lib/[^/]+/([^"\s]+)', apprun)
        if not m:
            raise SystemExit('the program is not named in AppRun')
        program = m.group(1)
        desktop = root.select(f'{pkg}.desktop').read_bytes()
        icon = root.select(f'{pkg}.png').read_bytes()

        # The .tar.gz.
        with tarfile.open(out_tgz, 'w:gz', compresslevel=9, format=tarfile.GNU_FORMAT) as t:
            n, _ = add_tree(t, bundle, top)
        print(f'{out_tgz}: {n} entries under {top}/')

        # The .deb's files.
        tmp = tempfile.mkdtemp(prefix='truly-deb-')
        data_path = os.path.join(tmp, 'data.tar.xz')
        with tarfile.open(data_path, 'w:xz', preset=9, format=tarfile.GNU_FORMAT) as t:
            for d in ('.', './opt'):
                t.addfile(info(d, tarfile.DIRTYPE, 0o755))
            _, size = add_tree(t, bundle, f'./opt/{pkg}')
            for d in ('./usr', './usr/bin', './usr/share', './usr/share/applications', './usr/share/icons',
                      './usr/share/icons/hicolor', './usr/share/icons/hicolor/256x256',
                      './usr/share/icons/hicolor/256x256/apps'):
                t.addfile(info(d, tarfile.DIRTYPE, 0o755))
            t.addfile(info(f'./usr/bin/{pkg}', tarfile.SYMTYPE, 0o777, link=f'/opt/{pkg}/{program}'))
            t.addfile(info(f'./usr/share/applications/{pkg}.desktop', tarfile.REGTYPE, 0o644, len(desktop)),
                      io.BytesIO(desktop))
            t.addfile(info(f'./usr/share/icons/hicolor/256x256/apps/{pkg}.png', tarfile.REGTYPE, 0o644, len(icon)),
                      io.BytesIO(icon))
        fields['Installed-Size'] = str((size + len(desktop) + len(icon)) // 1024 + 1)
        if 'Installed-Size' not in order:
            order.insert(order.index('Version') + 1 if 'Version' in order else 1, 'Installed-Size')
        text = ''.join(f'{k}: {fields[k]}\n' for k in order).encode('utf-8')
        ctl = io.BytesIO()
        with tarfile.open(fileobj=ctl, mode='w:xz', format=tarfile.GNU_FORMAT) as t:
            t.addfile(info('.', tarfile.DIRTYPE, 0o755))
            t.addfile(info('./control', tarfile.REGTYPE, 0o644, len(text)), io.BytesIO(text))
        with open(out_deb, 'wb') as out:
            out.write(b'!<arch>\n')
            ar_member(out, 'debian-binary', b'2.0\n')
            ar_member(out, 'control.tar.xz', ctl.getvalue())
            with open(data_path, 'rb') as f:
                ar_member(out, 'data.tar.xz', f.read())
        os.remove(data_path)
        os.rmdir(tmp)
        print(f'{out_deb}: {pkg} {fields.get("Version", "")}')
    finally:
        image.close()


if __name__ == '__main__':
    main()
