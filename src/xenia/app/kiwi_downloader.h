// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

#ifndef XENIA_APP_KIWI_DOWNLOADER_H_
#define XENIA_APP_KIWI_DOWNLOADER_H_

#include <cstdint>
#include <string>
#include <vector>

namespace xe {
namespace app {

// Kiwi360: GETs a URL into memory with the Android frontend's HTTP client
// (EmulatorActivity), blocking. Called on any thread. False if that fails.
bool KiwiDownload(const std::string& url, std::vector<uint8_t>& out);

}  // namespace app
}  // namespace xe

#endif  // XENIA_APP_KIWI_DOWNLOADER_H_
