"""Keep the writeback index in sync when an existing result is replaced."""

from pathlib import Path
import subprocess
import tempfile
import unittest


ENGINE = Path(__file__).resolve().parents[2] / "src/graphics/nvn_vulkan/engine"


class WritebackIndexReplacement(unittest.TestCase):
    def test_replacing_last_and_earlier_entries(self):
        source = (ENGINE / "xbg_game.cpp").read_text()
        start = source.index("static void publish_replaced_writeback(")
        function = source[start : source.index("\n}", start) + 2]
        program = r'''
#include "xbg_interval_index.h"
#include <cassert>
#include <cstdint>
#include <utility>
#include <vector>
struct PendingWriteback { uint64_t addr, bytes, version; };
uint64_t pending_writeback_version = 2;
XbgIntervalIndex wb_interval_index;
''' + function + r'''
int main() {
    std::vector<PendingWriteback> list{{0x1000, 256, 1}, {0x2000, 256, 2}};
    for (const auto &w : list) wb_interval_index.insert(w.version, w.addr, w.bytes);
    for (int i = 0; i != 10000; ++i) {
        // Exercise both an in-place replacement and moving an older entry.
        const size_t index = i % 2 ? 0 : list.size() - 1;
        publish_replaced_writeback(list, &list[index]);
        assert(wb_interval_index.size() == list.size());
        for (const auto &w : list) {
            uint64_t version = 0;
            assert(wb_interval_index.newest(w.addr, w.bytes, version));
            assert(version == w.version);
        }
    }
    for (const auto &w : list) wb_interval_index.erase(w.version, w.addr, w.bytes);
    assert(wb_interval_index.size() == 0);
    assert(!wb_interval_index.any(0x1000, 0x2000));
}
'''
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary)
            cpp, binary = path / "replacement.cpp", path / "replacement"
            cpp.write_text(program)
            subprocess.run(["c++", "-std=c++17", "-I", str(ENGINE), str(cpp),
                            "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True)


if __name__ == "__main__":
    unittest.main()
