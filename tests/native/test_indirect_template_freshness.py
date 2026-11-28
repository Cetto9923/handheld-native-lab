#!/usr/bin/env python3
"""A template from an in-flight producer slot must not be served.

find_indirect_template hands out the rows (instance counts, first index) of the
newest pending writeback covering the indirect address. The arguments themselves
are copied later through pending_view, so rows taken from a producer whose GPU
work has not landed draw with the previous producer's counts. On the Honor
airship that showed as the wing halo alternating between two states frame by
frame; the airship records ~9 submissions a frame against 16 slots, so the same
producer address comes back around every ~1.8 frames and a stale row is served
routinely.

The guard used to run only in indirect modes 2 and 3, so the default mode 0
served exactly that stale row. This fixture compiles the real lookup and pins
the rule for every mode.
"""
import subprocess
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
ENGINE = ROOT / "src/graphics/nvn_vulkan/engine"
SOURCE = (ENGINE / "xbg_game.cpp").read_text()


def section(text, start, end):
    offset = text.index(start)
    return text[offset:text.index(end, offset)]


LOOKUP = section(SOURCE, "bool find_indirect_template(", "\n}\n// Storage writebacks superseded") + "\n}\n"

FIXTURE = r'''
#include <atomic>
#include <cassert>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#define CPU_SCOPE(name) ((void)0)

struct VkDevice_T {};
struct VkFence_T {};
typedef VkDevice_T *VkDevice;
typedef VkFence_T *VkFence;
enum VkResult { VK_SUCCESS = 0, VK_NOT_READY = 1 };

constexpr unsigned kMaxSlots = 32;
struct OwnedIndirectBuffer {};
struct Buffer { uint64_t offset = 0; void *mapped = nullptr; };
struct Slot {
    bool recording = false, pending = false;
    VkFence fence = nullptr;
    std::vector<std::pair<uint64_t, uint64_t>> viewed;
};
struct Config { VkDevice device = nullptr; } cfg;
Slot slots[kMaxSlots];
unsigned slot_index = 0;
struct Stats {
    std::atomic<uint64_t> presents{0}, submissions{0};
} stats;
bool honor_pipeline_diagnostics = false;

static std::string last_log;
__attribute__((format(printf, 1, 2))) void xbg_logf(const char *fmt, ...) {
    char text[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(text, sizeof(text), fmt, args);
    va_end(args);
    last_log = text;
}

// The fence answers this fixture chooses per slot; -1 means "not submitted".
int fence_status[kMaxSlots];

static VkResult vkGetFenceStatus(VkDevice, VkFence fence) {
    const auto index = reinterpret_cast<uintptr_t>(fence) - 1;
    return fence_status[index] == 1 ? VK_SUCCESS : VK_NOT_READY;
}

struct XbgIndirectTemplateRow { uint64_t address = 0; uint32_t first_index = 0, index_count = 0; };
struct IndirectTemplateBatch {
    uint64_t address = 0, bytes = 0;
    std::vector<XbgIndirectTemplateRow> rows;
    std::shared_ptr<OwnedIndirectBuffer> owned;
};
struct PendingWriteback {
    uint64_t addr = 0, bytes = 0;
    Buffer buffer;
    const void *slot = nullptr;
    std::shared_ptr<IndirectTemplateBatch> indirect;
    std::shared_ptr<void> owner;
    uint64_t version = 0;
};

std::vector<PendingWriteback> pending_writebacks;
uint64_t pending_writeback_version = 0;
bool indirect_proof_enabled = true;
bool tmpl_freshness_enabled = true;
int indirect_mode = 0;
uint64_t nvn_find_calls = 0, nvn_find_scan_entries = 0, nvn_find_reason[8] = {}, nvn_find_outside_range = 0;
uint64_t nvn_wb_len_max = 0, nvn_wb_min_addr = 0, nvn_wb_max_end = 0;

static bool xbg_wb_overlaps(uint64_t a, uint64_t an, uint64_t b, uint64_t bn) {
    return a < b + bn && a + an > b;
}

static bool xbg_writeback_is_current_slot(const void *slot);
static bool xbg_writeback_slot_resolved(const void *slot);
@HELPERS@
@LOOKUP@
'''


def build_check():
    return r'''
static PendingWriteback make(const void *slot, uint64_t addr, uint32_t count) {
    auto batch = std::make_shared<IndirectTemplateBatch>();
    batch->address = addr;
    batch->bytes = 20;
    batch->rows.push_back({addr, 0, count});
    PendingWriteback w;
    w.addr = addr;
    w.bytes = 20;
    w.slot = slot;
    w.indirect = batch;
    w.version = ++pending_writeback_version;
    return w;
}

int main() {
    const uint64_t addr = 0x1000;
    XbgIndirectTemplateRow row{};

    for (int mode = 0; mode <= 3; ++mode) {
        indirect_mode = mode;
        slot_index = 0;

        // 1. A producer in the slot recording now is always usable.
        fence_status[0] = -1;
        pending_writebacks = {make(&slots[0], addr, 7)};
        assert(find_indirect_template(addr, row));
        assert(row.index_count == 7);

        // 2. A producer that was never submitted has no work in flight. Mode 3
        //    is stricter than freshness and refuses any other slot outright, so
        //    it is checked separately below.
        slots[1].pending = false;
        slots[1].fence = reinterpret_cast<VkFence>(uintptr_t(2));
        pending_writebacks = {make(&slots[1], addr, 9)};
        if (mode == 3) {
            assert(!find_indirect_template(addr, row));
        } else {
            assert(find_indirect_template(addr, row));
            assert(row.index_count == 9);
        }

        // 3. A producer that was submitted and has not signalled is refused in
        //    every mode. This is the airship case: the row would carry the
        //    previous producer's instance count.
        slots[2].pending = true;
        slots[2].fence = reinterpret_cast<VkFence>(uintptr_t(3));
        fence_status[2] = 0;
        stats.submissions = 100 + mode;
        pending_writebacks = {make(&slots[2], addr, 11)};
        assert(!find_indirect_template(addr, row));

        // 4. The same producer becomes usable once its fence signals, and the
        //    memo does not hold a stale "no" past that point.
        fence_status[2] = 1;
        stats.submissions = 200 + mode;
        if (mode == 3) {
            assert(!find_indirect_template(addr, row));
        } else {
            assert(find_indirect_template(addr, row));
            assert(row.index_count == 11);
        }

        // 5. Mode 3 additionally refuses any resolved producer outside the
        //    recording slot; modes 0..2 accept it.
        fence_status[2] = 1;
        stats.submissions = 300 + mode;
        pending_writebacks = {make(&slots[2], addr, 13)};
        const bool accepted = find_indirect_template(addr, row);
        if (mode == 3) assert(!accepted);
        else { assert(accepted); assert(row.index_count == 13); }
    }

    // 6. A mode-2 producer whose arguments were copied with its dispatch is
    //    settled there, so it is accepted even while its slot is in flight.
    indirect_mode = 2;
    slots[4].pending = true;
    slots[4].fence = reinterpret_cast<VkFence>(uintptr_t(5));
    fence_status[4] = 0;
    stats.submissions = 400;
    {
        PendingWriteback w = make(&slots[4], addr, 17);
        w.indirect->owned = std::make_shared<OwnedIndirectBuffer>();
        pending_writebacks = {w};
        assert(find_indirect_template(addr, row));
        assert(row.index_count == 17);
    }

    // 7. The memo is keyed per submission: two answers in one submission cost
    //    one fence query, and the next submission asks again.
    indirect_mode = 0;
    slots[6].pending = true;
    slots[6].fence = reinterpret_cast<VkFence>(uintptr_t(7));
    fence_status[6] = 0;
    stats.submissions = 500;
    pending_writebacks = {make(&slots[6], addr, 19)};
    assert(!find_indirect_template(addr, row));
    fence_status[6] = 1;
    assert(!find_indirect_template(addr, row));   // still the memoised answer
    stats.submissions = 501;
    assert(find_indirect_template(addr, row));    // a new submission re-queries

    // 8. The guard is switchable so the expensive CPU-index answer can be
    //    compared against the stale one in a single session (gfx-live-set
    //    "tmplfresh=0"). Off, the old behaviour returns: the in-flight
    //    producer's row is served again.
    indirect_mode = 0;
    tmpl_freshness_enabled = false;
    slots[8].pending = true;
    slots[8].fence = reinterpret_cast<VkFence>(uintptr_t(9));
    fence_status[8] = 0;
    stats.submissions = 600;
    pending_writebacks = {make(&slots[8], addr, 23)};
    assert(find_indirect_template(addr, row));
    assert(row.index_count == 23);
    tmpl_freshness_enabled = true;
    stats.submissions = 601;
    assert(!find_indirect_template(addr, row));

    return 0;
}
'''


def main():
    helpers = section(SOURCE, "static bool xbg_writeback_is_current_slot(const void *slot){",
                      "\nVkSemaphore submit_semaphores")
    fixture = (FIXTURE.replace('@HELPERS@', helpers).replace('@LOOKUP@', LOOKUP))
    with tempfile.TemporaryDirectory() as d:
        path = Path(d) / "test.cpp"
        path.write_text(fixture + build_check())
        binary = Path(d) / "test"
        subprocess.run(["clang++", "-std=c++17", "-O1", "-Wall", "-Wextra", "-Werror",
                        "-fsanitize=address,undefined", str(path), "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True)
    print("PASS indirect template freshness across modes 0..3, in-flight producer refused, "
          "mode-2 dispatch copy accepted, memo keyed per submission; device NOT_RUN")


if __name__ == "__main__":
    main()
