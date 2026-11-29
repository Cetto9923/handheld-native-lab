# 2026-11-29 双机（荣耀平板 GT Pro + Anbernic RG477M）v1.2.2 水都台阶闪烁根因定位、帧率优化与验收报告

## 1. 交付产物与版本信息

- **分支与工作树**：`task/T-122-flicker-perf`（`.local/worktrees/T-122-flicker-perf`，基于 `09bd86c` + 候选 46 精确源码重建基线 `9883ca0`）
- **发布版本**：`v1.2.2`（`versionCode=202`，`versionName="1.2.2"`）
- **APK 路径**：`/Users/yuyan9923/GitHub/ff-resonance-honor-gtpro/.local/release-1.2.2/FFRS-1.2.2-universal.apk`
- **APK SHA-256**：`49b131bc917580db7e4133c399a1df03cb5460a0c6752f19938f1b1407f38164`
- **签名证书 SHA-256**：`d11967a31fcef92f3d6b44adf9d9678c8d2b07bf8f3246d51a791617ed61f36e`
- **双机安装回读一致性**：
  - 荣耀平板 GT Pro（`A42BBB5109000333`，Adreno 735）：`base.apk` SHA-256 = `49b131bc917580db7e4133c399a1df03cb5460a0c6752f19938f1b1407f38164`
  - Anbernic RG477M（`RG477M01445122`，Mali-G615 MC6，`192.168.0.118:44869`）：`base.apk` SHA-256 = `49b131bc917580db7e4133c399a1df03cb5460a0c6752f19938f1b1407f38164`

## 2. 根因定位：第 3 章水都奥尔德里昂台阶闪烁

- **设备差异复现**：
  - **RG477M（v1.2.1）**：`roi_twostate.py --roi 0.45,0.58,0.60,0.85` 测得 `frames: 294, std: 1.33, delta: 2.54, transitions: 2, flip_rate: 0.137`（无离散双态闪烁）。
  - **荣耀平板 GT Pro（v1.2.1 基线）**：`roi_twostate.py --roi 0.43,0.55,0.58,0.85` 测得 `frames: 259, delta: 12.19, transitions: 9, flip_rate: 0.409`；`gfx-live-framedump=8`（`f136650..f136657.bin`）证实跳变发生在引擎 `Image` 内部（`rgb=147.25` vs `140.90`）。
- **逐项证伪**：
  - `occvisible=1`：`transitions: 28, flip_rate: 0.464`（未消除）
  - `computebarriernarrow=0 texelnarrow=0`：`transitions: 35, flip_rate: 0.484`（未消除）
  - `rbfullcopy=0 uppro=1 descmemo=0 xmemo=0 vcache=0 tpltexres=0`：`transitions: 52, flip_rate: 0.475`（未消除）
  - `eqalways=1 mipmaxlod0=1 pushmemo=0`：`transitions: 40, flip_rate: 0.487`（未消除）
  - `gfx-live-ab=setbypass`：`transitions: 15, flip_rate: 0.423`（未消除）
- **根因确认**：`src/graphics/nvn_vulkan/engine/xbg_game.cpp` 中 `sem_chain_enabled`（`gfx-sem-chain`）在 `FFRS_PROFILE_TABLET=1`（荣耀平板）默认开启为 `true`（RG477M 为 `false`）。多槽跨提交采用 timeline semaphore 链式同步在 Adreno 735 水都场景下引发跨帧渲染竞态，不仅导致台阶离散双态闪烁，还将水都帧率拖累至 `31–33 FPS`。
  - 单独关闭 `gfx-sem-chain=0`（不加 `gfx-full-barrier`）：左下台阶区域 `std: 0.06, delta: 0.17, transitions: 1, flip_rate: 0.139`；广场区域 `std: 0.29, delta: 0.71`；水都未录屏实测 FPS 跃升至 `49.3–56.7 FPS`（`submit_cpu_ms=8.7–11.3 ms, gpu_ms=15.1–15.3 ms`）。

## 3. 代码改动清单

1. **`src/graphics/nvn_vulkan/engine/xbg_game.cpp`**：
   - 将 `sem_chain_enabled` 默认值由 `tablet` 改为 `false`（保留 `gfx-sem-chain=1` 标记覆盖能力），根除荣耀平板水都台阶闪烁并恢复真实队列同步吞吐。
   - 合入 `candidate47-48-experiments.patch`：`DrawDescriptorScratch` 只读 `Descriptors` 即时复用与 `texel_acquire` 中 `pending_wb_may_overlap` / `pending_rep_may_overlap` 重叠判别优化，降低 CPU 提交开销。
2. **`src/android/app/gamewindow/AndroidManifest.xml`**：
   - 更新 `android:versionCode="202" android:versionName="1.2.2"`。
3. **`coordination/experiments/flicker-water-20261129/roi_twostate.py`**：
   - 沉淀可复用双态闪烁量化脚本。

## 4. 帧率优化实验与取舍结论

- **荣耀 CPU 亲和性对比（`prime` vs `big`）**：`prime`（默认）实测 `50.0–56.5 FPS`（`submit_cpu_ms=8.39–9.92 ms`），`big` 退化至 `49.7–50.2 FPS`（`submit_cpu_ms=15.65–16.17 ms`）。**保留 `prime`**。
- **RG477M `splitflush=1`（`gfx-slot-count=32`）**：在 1489-draw 第 5 章飞空艇火山场景下，`splitflush=0` 为 `22.1–25.3 FPS`（`gpu_ms=23.1–24.1 ms, sync_wb=0–1`），`splitflush=1` 退化至 `14.6–23.8 FPS`（`gpu_ms=25.4–40.6 ms, sync_wb=5–29`），原因系 Mali TBDR 中途刷出 tile buffer 开销。**证伪不合入**。
- **RG477M 内部动态分辨率下限（`rendermin=70` vs `60`）**：`guest_process.c:1192` 默认已为 `60`，且飞空艇火山为 CPU 受限（`submit_cpu_ms=28–31 ms` -> `1.2.2-rc1` 优化后降至 `25.0–29.5 ms`）。

## 5. 主机门禁与双机实测结果

### 主机测试（`T-122-flicker-perf`）
- `python3 -m pytest tests/device/test_writeback_index_replacement.py -q`：`1 passed in 0.66s`（退出码 `0`）。
- 注：`test_target_fps_marker.py` 与 `test_profile_environment.py` 依赖主工作区未提交的 `guest_process_get_target_fps` 新夹具，在本基线分支未采用。

### 荣耀平板 GT Pro（`A42BBB5109000333`，零临时标记）
- **第 3 章水都奥尔德里昂（`1.2.2-rc1` 实录 + `roi_twostate.py`）**：
  - 主台阶区 `--roi 0.43,0.55,0.58,0.85`（388 帧）：`transitions: 1`（**0 次闪烁**）。
  - 左下台阶区 `--roi 0.10,0.70,0.24,0.95`（389 帧）：`transitions: 1`（**0 次闪烁**）。
  - 未录屏帧率：**49.5–51.0 FPS**（`submit_cpu_ms=10.5–11.8 ms, gpu_ms=15.2–15.6 ms`）。
- **第 4 章兵器工厂（`1.2.2-rc1`）**：**41.9–59.9 FPS**（`submit_cpu_ms=5.5–8.7 ms, gpu_ms=10.8–23.3 ms`）。
- **第 5 章飞空艇地面（`1.2.2` 槽位 `07` 实机截图）**：**59.9 FPS**，地形/悬崖/铁轨/阴影完整，0 丢面。
- **第 1 章土之神殿（`1.2.2` 槽位 `03` 实机截图）**：**53.9 FPS**，紫色法阵与体积光完整。
- **崩溃扫描**：`logcat -d` 崩溃特征命中数 `0`。

### Anbernic RG477M（`192.168.0.118:44869`，零临时标记）
- **第 3 章水都奥尔德里昂（`1.2.2` 槽位 `07` 实机截图 + 4 秒录屏 `rg_122_water.mp4`）**：
  - `roi_twostate.py --roi 0.45,0.58,0.60,0.85`（179 帧）：`std: 0.02, delta: 0.05, transitions: 1`（**0 次闪烁**），光照与紫色存档阵完整。
- **第 1 章土之神殿（`1.2.2` 槽位 `05` 实机截图）**：**52.9 FPS**，紫色法阵与体积光完整。
- **第 4 章兵器工厂入口（`1.2.2` 槽位 `08` 实机截图 / `1.2.2-rc1` 日志）**：**59.9 FPS**（`rc1` 区间 `58.4–60.3 FPS`，`submit_cpu_ms=4.25 ms, gpu_ms=14.0–14.7 ms`）。
- **第 5 章飞空艇火山重负载（`1.2.2-rc1` 1483 draws）**：`submit_cpu_ms` 由 `28.8–31.7 ms` 降至 `25.0–29.5 ms`，最高 `27.0 FPS`（HUD `28.0 FPS`，较基线 `22.1–25.3 FPS` 明显提升；极端 1483-draw 大地图飞行仍受限于主解释器单线程 CPU 上限，其余常规探索/神殿/工厂场景均达到 `50–60 FPS`）。
- **崩溃扫描**：`logcat -d` 崩溃特征命中数 `0`。
