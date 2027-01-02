"""An ad hoc .ipa's over-the-air install manifest (2026-12-18).

    python tools\\apple\\ipa_manifest.py <app.ipa> <out.plist> <the .ipa's https URL>

An iPhone cannot install a plain .ipa link: Safari opens
itms-services://?action=download-manifest&url=<this manifest>, which names
the .ipa and the app's bundle id, version and title. They are read from the
IPA's own Payload/<App>.app/Info.plist, so the manifest always matches the
file beside it. deploy.ps1 runs this when it publishes an .ipa and sends the
manifest up next to it (downloads/<same name>.plist). Only an iPhone whose
UDID is in the ad hoc profile the IPA was signed with can install it.
"""

import plistlib
import re
import sys
import zipfile


def main():
    ipa, out, url = sys.argv[1:4]
    with zipfile.ZipFile(ipa) as z:
        names = [n for n in z.namelist() if re.fullmatch(r"Payload/[^/]+\.app/Info\.plist", n)]
        if len(names) != 1:
            sys.exit(f"{ipa}: expected one Payload/<App>.app/Info.plist, found {len(names)}")
        info = plistlib.loads(z.read(names[0]))
    bundle = info["CFBundleIdentifier"]
    version = info.get("CFBundleShortVersionString") or info.get("CFBundleVersion") or "1.0"
    title = info.get("CFBundleDisplayName") or info.get("CFBundleName") or bundle
    manifest = {
        "items": [{
            "assets": [{"kind": "software-package", "url": url}],
            "metadata": {
                "bundle-identifier": bundle,
                "bundle-version": version,
                "kind": "software",
                "title": title,
            },
        }]
    }
    with open(out, "wb") as f:
        plistlib.dump(manifest, f, fmt=plistlib.FMT_XML)
    print(f"{bundle} {version} ({info.get('CFBundleVersion')}) \"{title}\"")


if __name__ == "__main__":
    main()
