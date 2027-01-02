"""Patches Flutter's web build to finish from prebuilt kernels (2026-12-21).

The web build (WebAssembly with its JavaScript fallback) of a Truly app is
finished on a GitHub runner from kernels compiled on the user's PC
(tools/apple/kernel.ps1, New-WebKernels), as the Android, iPhone, Windows and
Linux builds are: the public repo holds no Dart source. Copied into every
build repo as .github/scripts/patch_flutter_web.py and run by
.github/scripts/use_kernel.sh web, which then rebuilds the Flutter tool.

  python3 -I patch_flutter_web.py <FLUTTER_ROOT>

Two changes to packages/flutter_tools/lib/src/build_system/targets/web.dart,
each taking effect only when its environment variable names a kernel:
  TRULY_PREBUILT_WASM_DILL: Dart2WasmTarget compiles that kernel with
    --phases=tfa,codegen,opt instead of main.dart (every other flag as
    Flutter passes it: the PC ran the cfe phase with the same ones).
  TRULY_PREBUILT_JS_DILL: Dart2JSTarget takes that kernel as its app.dill
    instead of running its --cfe-only step; its second step runs as always.
Each old text must be there exactly once: a Flutter whose web.dart differs
stops the build here instead of building something else.
"""
import pathlib
import sys

WASM_OLD = """      '-o',
      outputWasmFile.path,
      environment.buildDir.childFile('main.dart').path, // dartfile
    ];"""
WASM_NEW = """      '-o',
      outputWasmFile.path,
      ...trulyWasmEntry(environment),
    ];"""

JS_OLD = """    await processUtils.run(cfeCompilationArgs, throwOnError: true);"""
JS_NEW = """    final String? trulyJsDill = globals.platform.environment['TRULY_PREBUILT_JS_DILL'];
    if (trulyJsDill != null && trulyJsDill.isNotEmpty) {
      environment.fileSystem.file(trulyJsDill).copySync(environment.buildDir.childFile('app.dill').path);
    } else {
      await processUtils.run(cfeCompilationArgs, throwOnError: true);
    }"""

TAIL = """

/// Truly Suite (patch_flutter_web.py): the prebuilt dart2wasm kernel and the
/// phases left to run, else Flutter's own entry point.
List<String> trulyWasmEntry(Environment environment) {
  final String? dill = globals.platform.environment['TRULY_PREBUILT_WASM_DILL'];
  if (dill != null && dill.isNotEmpty) {
    return <String>['--phases=tfa,codegen,opt', dill];
  }
  return <String>[environment.buildDir.childFile('main.dart').path];
}
"""


def main() -> int:
    root = pathlib.Path(sys.argv[1])
    target = root / 'packages' / 'flutter_tools' / 'lib' / 'src' / 'build_system' / 'targets' / 'web.dart'
    text = target.read_text(encoding='utf-8')
    if 'trulyWasmEntry' in text:
        print('web.dart is patched already')
        return 0
    for old, new in ((WASM_OLD, WASM_NEW), (JS_OLD, JS_NEW)):
        count = text.count(old)
        if count != 1:
            print(f'web.dart: expected the text once, found it {count} times:\n{old}', file=sys.stderr)
            return 1
        text = text.replace(old, new)
    text += TAIL
    target.write_text(text, encoding='utf-8')
    print('web.dart patched: TRULY_PREBUILT_WASM_DILL, TRULY_PREBUILT_JS_DILL')
    return 0


if __name__ == '__main__':
    sys.exit(main())
