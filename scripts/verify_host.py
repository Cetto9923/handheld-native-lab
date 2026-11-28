#!/usr/bin/env python3
"""Reproduce ordinary host checks, retaining actual process return codes.

This suite never launches a game entry, emulator, or device. An explicit
--game-leaf option executes one byte-identified routine from the local module.
Success proves only the named host checks, not Android or playable gates.
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=Path('.local/host-verification'))
    parser.add_argument('--module', type=Path, default=Path('.local/uncompressed/main.bin'))
    parser.add_argument('--runtime-contracts', action='store_true',
                        help='run ordinary synchronization, reservation, isolated TLS and exit contracts on macOS ARM64')
    parser.add_argument('--game-leaf', action='store_true',
                        help='compare one original local game routine with its mathematical oracle')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    module = args.module if args.module.is_absolute() else root / args.module
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    results = []
    extra_artifacts = []
    module_before = hashlib.sha256(module.read_bytes()).hexdigest() if module.is_file() else None

    def run(name, command, expected=0):
        start = datetime.datetime.now(datetime.timezone.utc).isoformat()
        try:
            process = subprocess.run([str(x) for x in command], cwd=root,
                                     capture_output=True, timeout=120)
            code, stdout, stderr = process.returncode, process.stdout, process.stderr
            passed = code == expected
        except subprocess.TimeoutExpired as error:
            code, stdout, stderr, passed = None, error.stdout or b'', error.stderr or b'', False
        (out / f'{name}.stdout').write_bytes(stdout)
        (out / f'{name}.stderr').write_bytes(stderr)
        result = dict(name=name, command=[str(x) for x in command],
                      started_at=start, return_code=code, expected_return_code=expected,
                      passed=passed)
        results.append(result)
        print(f'{name}: return_code={code}, expected={expected}, passed={passed}', flush=True)
        return passed

    cc = shutil.which('clang')
    cmake = shutil.which('cmake') or '/opt/homebrew/bin/cmake'
    if not cc or not Path(cmake).exists():
        parser.error('clang and CMake are required; no tools are installed by this runner')
    native = out / 'nso_call'
    graphics = out / 'test_nvn_dispatch'
    coverage = out / 'nvn_coverage'
    include = '-Isrc/graphics/nvn/include'
    common = [cc, '-std=c11', '-D_POSIX_C_SOURCE=200809L', '-Wall', '-Wextra', '-Werror',
              '-pthread', include, 'src/graphics/nvn/src/nvn_dispatch.c']
    if run('nvn-build', common + ['tests/graphics/test_nvn_dispatch.c', '-o', graphics]):
        run('nvn-tests', [graphics])
    if run('nvn-coverage-build', common + ['tests/graphics/nvn_coverage.c', '-o', coverage]):
        # Missing renderer functions are an explicit failed game-stage gate.
        # Return 3 is expected for this host diagnostic, not a rendering pass.
        run('nvn-coverage', [coverage, 'evidence/nvn/main_nvn_ids.txt'], expected=3)
    if run('loader-build', [cc, '-O2', '-Wall', '-Wextra',
                            'src/runtime/nso/nso_loader.c', 'src/runtime/nso/nso_call.c',
                            '-ldl', '-o', native]):
        if module.exists():
            run('module-load-info', [native, module.resolve(), '--info'])
        else:
            results.append(dict(name='module-load-info', passed=False,
                                blocked='local unpacked game module is absent'))
    if args.runtime_contracts:
        if platform.system() != 'Darwin' or platform.machine() != 'arm64':
            results.append(dict(name='runtime-contracts', passed=False,
                                blocked='these independent VM/TLS contracts require macOS ARM64'))
        else:
            command_capacity = out / 'command-buffer-capacity'
            run('command-buffer-capacity-contract', ['bash', 'scripts/runtime/build_nvn_command_buffer_capacity_contract.sh', command_capacity])
            extra_artifacts.append(command_capacity / 'capacity-contract')
            contracts = [('mutex', 'mutex', 'mutex_contract'),
                         ('address-region', 'address_region', 'address_region_contract'),
                         ('guest-tls', 'guest_tls', 'guest_tls_threads'),
                         ('exit-registry', 'exit_registry', 'exit_registry_contract')]
            for name, implementation, harness in contracts:
                binary = out / ('test-' + name)
                extra_artifacts.append(binary)
                sources = [f'src/runtime/hle/{implementation}.c', f'tests/native/{harness}.c']
                flags = [cc, '-O2', '-Wall', '-Wextra', '-Werror', '-pthread']
                if name == 'mutex':
                    mutex_obj = out / 'mutex.o'
                    clock_obj = out / 'host-monotonic-cond.o'
                    extra_artifacts.extend([mutex_obj, clock_obj])
                    built = run(name + '-impl', flags + ['-include', 'tests/native/host_monotonic_cond.h',
                                                         '-c', sources[0], '-o', mutex_obj])
                    built = built and run(name + '-clock', [cc, '-O2', '-Wall', '-Wextra', '-Werror',
                                                            '-c', 'tests/native/host_monotonic_cond.c', '-o', clock_obj])
                    built = built and run(name + '-build', flags + [str(mutex_obj), str(clock_obj), sources[1], '-o', binary])
                elif name == 'exit-registry':
                    built = run(name + '-build', flags + sources + ['tests/native/host_exit_registry_stub.c', '-o', binary])
                else:
                    built = run(name + '-build', flags + sources + ['-o', binary])
                if built:
                    run(name + '-contract', [binary])
                    if name == 'guest-tls':
                        run(name + '-host-control', [binary, '--host-only-control'])
                    if name == 'exit-registry':
                        run('normal-exit', [binary, '--normal-exit'], expected=23)
                        run('immediate-exit', [binary, '--immediate-exit'], expected=24)
                        normal = (out / 'normal-exit.stdout').read_text()
                        immediate = (out / 'immediate-exit.stdout').read_text()
                        message = 'guest normal-exit callback executed'
                        results.append(dict(name='exit-callback-policy',
                                            passed=normal.count(message) == 1 and message not in immediate))
    if args.game_leaf:
        expected_sha = '6e6d1f3cd1672243e2ed344cc1b8849b85437d41bdecec81a5f9181e472d68a5'
        if platform.machine() != 'arm64' or module_before != expected_sha:
            results.append(dict(name='game-leaf', passed=False,
                                blocked='native ARM64 and the byte-identified local module are required'))
        else:
            leaf = out / 'game-leaf'
            extra_artifacts.append(leaf)
            if run('game-leaf-build', [cc, '-O2', '-Wall', '-Wextra', '-Werror',
                                       'src/runtime/nso/nso_loader.c',
                                       'tests/native/game_leaf_sample.c', '-o', leaf]):
                run('game-leaf-comparison', [leaf, module.resolve()])
    event_binary = out / 'test-event-finalize'
    extra_artifacts.append(event_binary)
    event_flags = [cc, '-std=c11', '-Wall', '-Wextra', '-pthread', '-fsanitize=address,undefined']
    if run('event-finalize-asan-build', event_flags + [
            'src/runtime/hle/nso_host.c', 'tests/native/event_finalize_contract.c',
            'tests/native/event_finalize_stubs.c', '-o', event_binary]):
        run('event-finalize-asan', [event_binary])
    event_tsan = out / 'test-event-finalize-tsan'
    extra_artifacts.append(event_tsan)
    tsan_flags = [cc, '-std=c11', '-Wall', '-Wextra', '-pthread', '-fsanitize=thread']
    if run('event-finalize-tsan-build', tsan_flags + [
            'src/runtime/hle/nso_host.c', 'tests/native/event_finalize_contract.c',
            'tests/native/event_finalize_stubs.c', '-o', event_tsan]):
        run('event-finalize-tsan', [event_tsan])
    retire_binary = out / 'test-event-retire'
    extra_artifacts.append(retire_binary)
    if run('event-retire-asan-build', event_flags + [
            'src/runtime/hle/nso_host.c', 'tests/native/event_retire_contract.c',
            'tests/native/event_finalize_stubs.c', '-o', retire_binary]):
        run('event-retire-asan', [retire_binary])
    retire_tsan = out / 'test-event-retire-tsan'
    extra_artifacts.append(retire_tsan)
    if run('event-retire-tsan-build', tsan_flags + [
            'src/runtime/hle/nso_host.c', 'tests/native/event_retire_contract.c',
            'tests/native/event_finalize_stubs.c', '-o', retire_tsan]):
        run('event-retire-tsan', [retire_tsan])
    save_binary = out / 'test-save-commit'
    extra_artifacts.append(save_binary)
    if run('save-commit-build', [cc, '-std=c11', '-Wall', '-Wextra', '-pthread', '-fsanitize=address,undefined',
                                  'src/runtime/hle/nso_host.c', 'tests/native/save_commit_host_contract.c',
                                  'tests/native/event_finalize_stubs.c', '-o', save_binary]):
        run('save-commit-contract', [save_binary])
    warm_flush = out / 'test-warm-flush'
    extra_artifacts.append(warm_flush)
    warm_cxx = shutil.which('clang++') or shutil.which('c++')
    if not warm_cxx:
        results.append(dict(name='warm-flush-build', passed=False,
                            blocked='a C++ compiler is required for the warm flush contract'))
    elif run('warm-flush-build', [warm_cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-pthread',
                                  '-Isrc/graphics/nvn_vulkan/engine',
                                  'tests/graphics/test_warm_flush_contract.cpp', '-o', str(warm_flush)]):
        run('warm-flush-contract', [warm_flush, str(root)])
    run('portable-package', [sys.executable, '-m', 'unittest',
                              'tests.installer.test_package_honor_portable'])
    # Where a whole image upload goes: the Mali of the RG477M takes it ahead of
    # the submission, Adreno keeps it inside the pass. The rule is pure, so the
    # host states both sides.
    upload_policy_cxx = shutil.which('clang++') or cc
    upload_policy_binary = out / 'test-upload-prologue-policy'
    extra_artifacts.append(upload_policy_binary)
    if run('upload-prologue-policy-build', [upload_policy_cxx, '-std=c++17', '-O1', '-g',
                                            '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                            'tests/device/test_upload_prologue_policy.cpp',
                                            '-o', upload_policy_binary]):
        run('upload-prologue-policy-contract', [upload_policy_binary])
    run('upload-cpu-preserve-contract', ['python3', 'tests/device/test_upload_cpu_preserve.py'])
    # Normal loading preserves the game's depth output. A FragCoord read
    # alone cannot establish that its computed FragDepth is redundant.
    # The legacy strip is available only as an explicit diagnostic.
    frag_depth_cxx = shutil.which('clang++') or cc
    frag_depth_binary = out / 'test-frag-depth-strip'
    extra_artifacts.append(frag_depth_binary)
    if run('frag-depth-strip-build', [frag_depth_cxx, '-std=c++17', '-O1', '-g',
                                       '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                       'tests/device/test_frag_depth_strip.cpp',
                                       '-o', frag_depth_binary]):
        run('frag-depth-strip-contract', [frag_depth_binary])
    spirv_as = shutil.which('spirv-as')
    spirv_val = shutil.which('spirv-val')
    if spirv_as and spirv_val:
        integer_dir = out / 'integer-buffer'
        run('integer-buffer-contract', ['bash', 'scripts/android/verify_integer_buffer.sh', integer_dir])
        extra_artifacts.append(integer_dir / 'test_integer_buffer')
        identity_dir = out / 'shader-identity'
        run('shader-identity-contract', ['bash', 'scripts/android/verify_shader_identity.sh', identity_dir])
        extra_artifacts.append(identity_dir / 'test_shader_identity')
        vertex_dir = out / 'vertex-input'
        run('vertex-input-contract', ['bash', 'scripts/android/verify_vertex_input.sh', vertex_dir])
        extra_artifacts.append(vertex_dir / 'test_spirv_vertex_input')
        narrow_dir = out / 'narrow-subgroup'
        run('narrow-subgroup-contract', ['bash', 'scripts/android/verify_spirv_narrow.sh', narrow_dir])
        extra_artifacts.append(narrow_dir / 'test_spirv_narrow')
        precise_dir = out / 'position-precision'
        run('position-precision-contract', ['bash', 'scripts/android/verify_spirv_precise.sh', precise_dir])
        extra_artifacts.append(precise_dir / 'test_spirv_precise')
        texel_dir = out / 'texel-snapshot'
        run('texel-snapshot-contract', ['bash', 'scripts/android/verify_texel_snapshot.sh', texel_dir])
        extra_artifacts.append(texel_dir / 'test_texel_snapshot')
        indirect_binary = out / 'test-draw-indirect-plan'
        extra_artifacts.append(indirect_binary)
        if run('draw-indirect-plan-build', [cc, '-std=c11', '-Wall', '-Wextra', '-Werror',
                                          '-fsanitize=address,undefined',
                                          'src/graphics/nvn_vulkan/engine/xbg_draw_plan.c',
                                          'tests/device/test_draw_indirect_plan.c', '-o', indirect_binary]):
            run('draw-indirect-plan-contract', [indirect_binary])
        typed_dir = out / 'typed-storage'
        typed_dir.mkdir(parents=True, exist_ok=True)
        typed_spv = []
        for fixture in ('typed_storage_uint', 'typed_storage_shared_image', 'typed_storage_formatless_read',
                        'typed_storage_game_declared', 'typed_storage_duplicate_types'):
            spv = typed_dir / (fixture + '.spv')
            if run('typed-storage-assemble-' + fixture, [spirv_as, '--target-env', 'vulkan1.1',
                                              'tests/device/' + fixture + '.spvasm', '-o', spv]):
                typed_spv.append(spv)
        typed_cxx = shutil.which('clang++') or cc
        typed_binary = out / 'test-typed-storage'
        extra_artifacts.append(typed_binary)
        if len(typed_spv) == 5 and run('typed-storage-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                    '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                    'tests/device/test_typed_storage.cpp', '-o', typed_binary]):
            run('typed-storage-contract', [typed_binary, typed_spv[0], typed_spv[1], typed_spv[2],
                                       typed_dir / 'typed_storage_out.spv', typed_spv[3],
                                       typed_dir / 'typed_storage_buffer_out.spv',
                                       '--duplicate-types', typed_spv[4], typed_dir / 'duplicate'])
            run('typed-storage-val', [spirv_val, '--target-env', 'vulkan1.1', typed_dir / 'typed_storage_out.spv'])
            # Validate the native bound format and every extended-format case.
            run('typed-storage-buffer-val', [spirv_val, '--target-env', 'vulkan1.1', typed_dir / 'typed_storage_buffer_out.spv'])
            for image_format in (6, 7, 9, 25, 26, 27, 28, 29, 35, 36, 37, 38, 39):
                run('typed-storage-extended-val-' + str(image_format),
                    [spirv_val, '--target-env', 'vulkan1.1',
                     typed_dir / ('typed_storage_out.spv.extended-' + str(image_format) + '.spv')])
            for variant in ('reused', 'private', 'split', 'late-source', 'late-typed',
                            'late-pointer-source', 'late-pointer-typed',
                            'copy-11.source', 'copy-11.refused', 'copy-12.source', 'copy-12.refused'):
                run('typed-storage-duplicate-val-' + variant,
                    [spirv_val, '--target-env', 'vulkan1.1', typed_dir / ('duplicate.' + variant + '.spv')])
        # The real module that crashed the 1.0.9 battle settle scene on the Honor
        # tablet (c11e2f23ff063e85) declares its own typed storage images. The game
        # data is not in the repository, so this check runs only when the module
        # has been extracted locally; otherwise it is skipped and says so.
        real_module = Path(os.environ.get('FFRS_REAL_MODULE', '')) if os.environ.get('FFRS_REAL_MODULE') else None
        if real_module and real_module.is_file():
            real_binary = out / 'test-typed-storage-real'
            extra_artifacts.append(real_binary)
            if run('typed-storage-real-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_real_module.cpp', '-o', real_binary]):
                run('typed-storage-real-contract', [real_binary, str(real_module)])
        else:
            print('typed-storage-real-contract: SKIPPED, set FFRS_REAL_MODULE to the extracted c11e2f23ff063e85.spv',
                  flush=True)
        # The real battle module that aborted the RG477M (Mali-G615) with
        # "FATAL: Texel format lacks formatless-write support". Like the module
        # above it is not in the repository, so the check runs only when the
        # module has been extracted locally; otherwise it is skipped and says so.
        real_texel = Path(os.environ.get('FFRS_REAL_TEXEL_MODULE', '')) if os.environ.get('FFRS_REAL_TEXEL_MODULE') else None
        if real_texel and real_texel.is_file():
            real_texel_binary = out / 'test-typed-storage-real-texel'
            extra_artifacts.append(real_texel_binary)
            if run('typed-storage-real-texel-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_real_texel.cpp', '-o', real_texel_binary]):
                run('typed-storage-real-texel-contract', [real_texel_binary, str(real_texel)])
        else:
            print('typed-storage-real-texel-contract: SKIPPED, set FFRS_REAL_TEXEL_MODULE to the extracted 3b6302a58b86a34a.spv',
                  flush=True)
        # The second module the RG477M reached after that one: its bindings 29
        # and 35 share one storage image type, so the typed-storage rewrite
        # refused it. Same rule as above: the module is not in the repository.
        shared_module = Path(os.environ.get('FFRS_REAL_SHARED_MODULE', '')) if os.environ.get('FFRS_REAL_SHARED_MODULE') else None
        if shared_module and shared_module.is_file() and real_texel and real_texel.is_file():
            shared_binary = out / 'test-typed-storage-real-shared'
            extra_artifacts.append(shared_binary)
            if run('typed-storage-real-shared-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_real_texel.cpp', '-o', shared_binary]):
                run('typed-storage-real-shared-contract', [shared_binary, str(real_texel), str(shared_module)])
        else:
            print('typed-storage-real-shared-contract: SKIPPED, set FFRS_REAL_SHARED_MODULE to the extracted 9bee7f09d6c655c3.spv',
                  flush=True)
        # A shared image type declares one format for every binding that uses
        # it. When the bindings of the group need different bound view
        # formats, the type has to be split: every binding of the group gets a
        # private copy of the type and declares its own format. The module is
        # the one the RG477M aborted on (ba0d8842fa53e521), or the shared
        # module above when no separate one is named.
        # The second module the RG477M aborted on: d201be268f66c813. Its
        # bindings 35 and 41 share one formatless storage image type whose
        # sampled type is float, while the guest binds an R32_SINT view. The
        # engine has to align the view's numeric class with the module's
        # sampled type, or the declared format violates VUID
        # StandaloneSpirv-Image-04965 and the module stays formatless.
        class_module = Path(os.environ.get('FFRS_REAL_CLASS_MODULE', '')) if os.environ.get('FFRS_REAL_CLASS_MODULE') else None
        class_binary = out / 'test-typed-storage-class-align'
        extra_artifacts.append(class_binary)
        class_out = typed_dir / 'typed_storage_class_align_out.spv'
        if class_module and class_module.is_file():
            if run('typed-storage-class-align-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_class_align.cpp', '-o', class_binary]):
                if run('typed-storage-class-align-contract', [class_binary, str(class_module), str(class_out)]):
                    run('typed-storage-class-align-val', [spirv_val, '--target-env', 'vulkan1.1', class_out])
        else:
            print('typed-storage-class-align-contract: SKIPPED, set FFRS_REAL_CLASS_MODULE to the extracted d201be268f66c813.spv',
                  flush=True)
        # The capability gate of the Mali patch: the class alignment only runs on a
        # device that cannot do a formatless storage write. The rule is pure, so the
        # host states both sides: with the capability the guest's format is bound
        # unchanged, without it the module's class is substituted.
        gate_binary = out / 'test-typed-storage-capability-gate'
        extra_artifacts.append(gate_binary)
        if class_module and class_module.is_file():
            if run('typed-storage-capability-gate-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_capability_gate.cpp', '-o', gate_binary]):
                run('typed-storage-capability-gate-contract', [gate_binary, str(class_module)])
        else:
            print('typed-storage-capability-gate-contract: SKIPPED, set FFRS_REAL_CLASS_MODULE to the extracted d201be268f66c813.spv',
                  flush=True)
        split_module = Path(os.environ.get('FFRS_REAL_SPLIT_MODULE', '')) if os.environ.get('FFRS_REAL_SPLIT_MODULE') else shared_module
        split_binary = out / 'test-typed-storage-split'
        extra_artifacts.append(split_binary)
        split_out = typed_dir / 'typed_storage_split_out.spv'
        if split_module and split_module.is_file():
            if run('typed-storage-split-build', [typed_cxx, '-std=c++17', '-O1', '-g',
                                                '-fsanitize=address,undefined', '-Wall', '-Wextra',
                                                'tests/device/test_typed_storage_split.cpp', '-o', split_binary]):
                if run('typed-storage-split-contract', [split_binary, str(split_module), str(split_out)]):
                    run('typed-storage-split-val', [spirv_val, '--target-env', 'vulkan1.1', split_out])
        else:
            print('typed-storage-split-contract: SKIPPED, set FFRS_REAL_SPLIT_MODULE to the extracted ba0d8842fa53e521.spv',
                  flush=True)
    else:
        print('typed-storage-contract: SKIPPED, spirv-as and spirv-val are not installed', flush=True)
    run('warm-list-identity-contract', [sys.executable, '-m', 'unittest',
                                       'tests.installer.test_pipeline_warm_inspector',
                                       'tests.installer.test_pipeline_warm_index'])
    run('warm-layout-validation-contract', [sys.executable,
                                          'tests/native/test_warm_layout_validation.py'])
    run('indexed-bbox-ready-contract', [sys.executable,
                                      'tests/native/test_indexed_bbox_ready.py'])
    run('api-breadcrumb-contract', [sys.executable,
                                    'tests/native/test_api_breadcrumb.py'])
    run('vivo-indexed-fallback-contract', [sys.executable,
                                           'tests/native/test_vivo_indexed_fallback.py'])
    run('indirect-template-freshness-contract', [sys.executable,
                                                 'tests/native/test_indirect_template_freshness.py'])
    run('epoch-prefix-contract', [sys.executable,
                                  'tests/native/test_epoch_prefix_contract.py'])
    run('eqalways-contract', [sys.executable,
                              'tests/native/test_eqalways_contract.py'])
    run('arsenal-interface-contract', [sys.executable, '-m', 'unittest',
                                       'tests.native.test_arsenal_interface'])
    run('apk-warm-seed-contract', [sys.executable, '-m', 'unittest',
                                  'tests.installer.test_apk_pipeline_warm_seed'])
    run('save-export-lifecycle-contract', [sys.executable, '-m', 'unittest',
                                         'tests.installer.test_save_export_lifecycle'])
    run('touch-pad-menu-contract', [sys.executable, '-m', 'unittest',
                                   'tests.installer.test_touch_pad_menu'])
    run('fps-overlay-contract', [sys.executable, '-m', 'unittest',
                                 'tests.installer.test_fps_overlay'])
    run('screen-rotation-contract', [sys.executable, '-m', 'unittest',
                                     'tests.installer.test_screen_rotation'])
    run('startup-cheats-contract', [sys.executable, '-m', 'unittest',
                                    'tests.native.test_startup_cheats'])
    run('pad-shortcut-contract', [sys.executable, '-m', 'unittest',
                                 'tests.installer.test_pad_shortcut'])
    run('unit-names-contract', [sys.executable, '-m', 'unittest',
                              'tests.installer.test_unit_names'])
    run('save-flow-contract', [sys.executable, '-m', 'unittest',
                             'tests.installer.test_save_flow'])
    run('diagnostic-report-contract', [sys.executable, '-m', 'unittest',
                                     'tests.installer.test_diagnostic_report'])
    run('arena-memory-policy-contract', [sys.executable, '-m', 'unittest',
                                        'tests.device.test_arena_memory_policy'])
    run('render-policy-contract', [sys.executable, '-m', 'unittest',
                                  'tests.device.test_render_policy'])
    run('display-settings-and-touch-contract', [sys.executable, '-m', 'unittest',
            'tests.device.test_target_fps_marker', 'tests.device.test_profile_environment',
            'tests.device.test_touch_r3'])
    run('add-on-content-contract', [sys.executable, '-m', 'unittest',
                                   'tests.device.test_add_on_content'])
    run('readback-fence-lifetime-contract', [sys.executable, '-m', 'unittest',
                                           'tests.device.test_readback_fence_lifetime'])
    run('pending-buffer-clear-contract', [sys.executable, '-m', 'unittest',
                                         'tests.device.test_pending_buffer_clear'])
    run('ordered-buffer-clear-contract', [sys.executable, '-m', 'unittest',
                                          'tests.device.test_ordered_buffer_clear'])
    run('pending-view-lifetime-contract', [sys.executable, '-m', 'unittest',
                                          'tests.device.test_pending_view_lifetime'])
    run('sample-usage-contract', [sys.executable, '-m', 'unittest',
                                  'tests.device.test_sample_usage'])
    run('linear-sample-contract', [sys.executable, '-m', 'unittest',
                                   'tests.device.test_linear_sample'])
    run('memory-pressure-contract', [sys.executable, '-m', 'unittest',
                                     'tests.device.test_memory_pressure'])
    run('memory-pressure-lifecycle', [sys.executable, '-m', 'unittest',
                                      'tests.installer.test_memory_pressure_lifecycle'])
    run('performance-hint-contract', [sys.executable, '-m', 'unittest',
                                     'tests.device.test_performance_hint'])
    run('probe-marker-poll-contract', [sys.executable, '-m', 'unittest',
                                       'tests.device.test_probe_marker_poll'])
    run('indirect-texel-residency-contract', [sys.executable, '-m', 'unittest',
                                            'tests.device.test_indirect_texel_residency'])
    run('typed-storage-static-contract', [sys.executable, '-m', 'unittest',
                                        'tests.device.test_typed_storage_static'])
    run('bridge-lookup-contract', [sys.executable, '-m', 'unittest',
                                   'tests.device.test_bridge_lookup'])
    run('program-lookup-contract', [sys.executable, '-m', 'unittest',
                                  'tests.device.test_program_lookup'])
    run('fresh-descriptor-cache-contract', [sys.executable, '-m', 'unittest',
                                          'tests.device.test_fresh_descriptor_cache'])
    run('uniform-arena-contract', [sys.executable, '-m', 'unittest',
                                  'tests.device.test_uniform_arena'])
    packed_dir = out / 'packed-shader-words'
    run('packed-shader-words-contract', ['bash', 'scripts/android/verify_packed_shader_words.sh', packed_dir])
    extra_artifacts.append(packed_dir / 'test_packed_shader_words')
    state_lookup_dir = out / 'render-state-lookup'
    run('render-state-lookup-contract', ['bash', 'scripts/runtime/verify_render_state_lookup.sh', state_lookup_dir])
    extra_artifacts.append(state_lookup_dir / 'render_state_lookup')
    run('engine-log-rotation', [sys.executable, '-m', 'unittest', 'tests.installer.test_engine_log_rotation'])
    run('present-outcome', [sys.executable, '-m', 'unittest', 'tests.installer.test_present_outcome'])
    probe = out / 'probe-build'

    if run('probe-configure', [cmake, '-S', 'src/android/native', '-B', probe,
                               '-DCMAKE_BUILD_TYPE=Release']):
        if run('probe-build', [cmake, '--build', probe, '-j', '2']):
            run('probe-json-tests', [sys.executable, 'tests/device/test_probe_output.py',
                                     probe / 'probe_rg477m'])
    hashes = {}
    for file in (native, graphics, coverage, probe / 'probe_rg477m', *extra_artifacts):
        if file.is_file():
            hashes[str(file)] = hashlib.sha256(file.read_bytes()).hexdigest()
    module_after = hashlib.sha256(module.read_bytes()).hexdigest() if module.is_file() else None
    if module_after != module_before:
        results.append(dict(name='input-unchanged', passed=False, blocked='local module changed during checks'))
    summary = dict(schema_version=1, scope='host build and ordinary functional checks; optional isolated game leaf',
                   source_head=subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=root,
                                              capture_output=True, text=True).stdout.strip(),
                   source_dirty=subprocess.run(['git', '--no-optional-locks', 'status', '--short'],
                                               cwd=root, capture_output=True, text=True).stdout,
                   checks=results, artifact_sha256=hashes,
                   input_sha256_before=module_before, input_sha256_after=module_after,
                   original_game_leaf_requested=args.game_leaf,
                   passed=all(item['passed'] for item in results),
                   game_entry='NOT_RUN', android_build='NOT_RUN',
                   title_screen='NOT_RUN', playable='NOT_RUN', device='NOT_RUN')
    (out / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
    return 0 if summary['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
