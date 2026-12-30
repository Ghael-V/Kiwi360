// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

// Kiwi360: page watches protect guest pages one by one in three views, and each
// change of protection inside a view is one more mapping of the process. At
// vm.max_map_count mprotect and mmap fail: the guest thread that writes to a
// watched page faults on it forever, and the next allocation of the driver or
// libc closes the app.
//
// Linux joins neighbours again once their protection is the same, but never in
// a view of a dmabuf (VM_PFNMAP), which is what guest physical memory is when
// the GPU driver allocates it (kiwi_guest_ram.h). There every page watched once
// stays a mapping of its own, and the count only grows. Mapping each run of
// pages with the same protection again, in one piece, undoes that and changes
// nothing else. If too many are left, the watches of the most fragmented blocks
// are released: the GPU copies of those pages reload when used.

#ifndef XENIA_KIWI_WATCH_RELIEF_H_
#define XENIA_KIWI_WATCH_RELIEF_H_

#include <atomic>
#include <cstdint>

namespace xe {

// Set when a watch couldn't be armed: writes to its pages go unnoticed until
// they are released.
extern std::atomic<bool> kiwi_watch_arm_failed;

// Protection changes the page watches cause, about the mappings they need. 0
// with no guest memory.
uint32_t KiwiCountWatchBoundaries();

// Joins the mappings of the guest memory views that have the same protection.
// Returns how many fewer there are.
uint32_t KiwiJoinMappings();

// Blocks of 64 pages with at least this many protection changes go first; with
// 1, every block with a watch next to an unwatched page, and with 0 all.
constexpr uint32_t kKiwiFragmentedBlockBoundaries = 4;

// Releases the watches of the blocks with at least |min_boundaries| of them,
// but the pages only the GPU has current data for. Returns the pages released.
uint32_t KiwiReleaseFragmentedWatches(uint32_t min_boundaries);

}  // namespace xe

#endif  // XENIA_KIWI_WATCH_RELIEF_H_
