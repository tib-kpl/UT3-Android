/**
 ******************************************************************************
 * Xenia : Xbox 360 Emulator Research Project                                 *
 ******************************************************************************
 * Copyright 2020 Ben Vanik. All rights reserved.                             *
 * Released under the BSD license - see LICENSE in the root for more details. *
 ******************************************************************************
 *
 * @modified    Tom Clay, 2026 - Adapted for ReXGlue runtime
 */

#include <rex/filesystem/vfs.h>
#include <rex/logging.h>
#include <rex/string.h>

#include <rex/filesystem/devices/host_path_entry.h>

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <mutex>
#include <unordered_map>

REXCVAR_DEFINE_BOOL(allow_game_relative_writes, false, "Filesystem",
                    "Not useful to non-developers. Allows code to write to paths "
                    "relative to game://. Used for "
                    "generating test data to compare with original hardware.");

namespace rex::filesystem {

namespace {

// The game's Coalesced.ini (an archive of its config files) with some of the
// [SystemSettings] of Xe-UTEngine.ini replaced, from the KEY=VALUE lines of the
// file named by UT3_QUALITY_FILE. It is built in memory when the game opens the
// archive, so it works for a disc image as well as for a folder, and leaves the
// game's own files alone. The archive is a BE u32 count (names + texts), then per
// file: BE u32 name length, name, BE u32 text length, text.
uint32_t ReadBE32(const uint8_t* p) {
  return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
}

void AppendBE32(std::vector<uint8_t>& out, uint32_t v) {
  out.push_back(uint8_t(v >> 24));
  out.push_back(uint8_t(v >> 16));
  out.push_back(uint8_t(v >> 8));
  out.push_back(uint8_t(v));
}

bool EndsWith(const std::string& s, const char* suffix) {
  size_t n = std::strlen(suffix);
  return s.size() >= n && s.compare(s.size() - n, n, suffix) == 0;
}

std::vector<std::pair<std::string, std::string>> LoadQualityEdits() {
  std::vector<std::pair<std::string, std::string>> edits;
  const char* path = std::getenv("UT3_QUALITY_FILE");
  if (!path || !path[0]) {
    return edits;
  }
  std::ifstream in(path);
  std::string line;
  while (std::getline(in, line)) {
    while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) {
      line.pop_back();
    }
    auto eq = line.find('=');
    if (eq == std::string::npos || eq == 0 || line[0] == '#') {
      continue;
    }
    edits.emplace_back(line.substr(0, eq), line.substr(eq + 1));
  }
  return edits;
}

bool PatchCoalesced(const std::vector<uint8_t>& in, std::vector<uint8_t>& out,
                    const std::vector<std::pair<std::string, std::string>>& edits) {
  if (in.size() < 4) {
    return false;
  }
  const uint32_t count = ReadBE32(in.data());
  size_t o = 4;
  AppendBE32(out, count);
  bool patched = false;
  for (uint32_t i = 0; i < count / 2; ++i) {
    if (o + 4 > in.size()) {
      return false;
    }
    const uint32_t name_len = ReadBE32(&in[o]);
    if (o + 8 + name_len > in.size()) {
      return false;
    }
    std::string name(reinterpret_cast<const char*>(&in[o + 4]), name_len);
    const uint32_t text_len = ReadBE32(&in[o + 4 + name_len]);
    const size_t text_at = o + 8 + name_len;
    if (text_at + text_len > in.size()) {
      return false;
    }
    std::string text(reinterpret_cast<const char*>(&in[text_at]), text_len);
    if (EndsWith(name.substr(0, name.find('\0')), "Xe-UTEngine.ini")) {
      size_t section = text.find("[SystemSettings]");
      if (section != std::string::npos) {
        for (const auto& [key, value] : edits) {
          size_t at = text.find("\n" + key + "=", section);
          if (at == std::string::npos) {
            continue;
          }
          size_t begin = at + 1 + key.size() + 1;
          size_t end = text.find('\n', begin);
          if (end == std::string::npos) {
            continue;
          }
          size_t value_end = end;
          if (value_end > begin && text[value_end - 1] == '\r') {
            --value_end;
          }
          text.replace(begin, value_end - begin, value);
          patched = true;
        }
      }
    }
    out.insert(out.end(), in.begin() + o, in.begin() + o + 4 + name_len);
    AppendBE32(out, uint32_t(text.size()));
    out.insert(out.end(), text.begin(), text.end());
    o = text_at + text_len;
  }
  out.insert(out.end(), in.begin() + o, in.end());
  return patched;
}

class MemoryFile : public File {
 public:
  MemoryFile(uint32_t access, Entry* entry, const std::vector<uint8_t>* data)
      : File(access, entry), data_(data) {}
  void Destroy() override { delete this; }
  X_STATUS ReadSync(std::span<uint8_t> buffer, size_t offset, size_t* out_bytes_read) override {
    if (offset >= data_->size()) {
      *out_bytes_read = 0;
      return X_STATUS_END_OF_FILE;
    }
    size_t n = std::min(buffer.size(), data_->size() - offset);
    std::memcpy(buffer.data(), data_->data() + offset, n);
    *out_bytes_read = n;
    return X_STATUS_SUCCESS;
  }
  X_STATUS WriteSync(std::span<const uint8_t>, size_t, size_t*) override {
    return X_STATUS_ACCESS_DENIED;
  }

 private:
  const std::vector<uint8_t>* data_;
};

class MemoryEntry : public Entry {
 public:
  MemoryEntry(const Entry& original, std::vector<uint8_t> data)
      : Entry(original.device(), original.parent(), original.path()), data_(std::move(data)) {
    attributes_ = original.attributes();
    size_ = data_.size();
    allocation_size_ = (data_.size() + 2047) & ~size_t(2047);
    create_timestamp_ = original.create_timestamp();
    access_timestamp_ = original.access_timestamp();
    write_timestamp_ = original.write_timestamp();
  }
  X_STATUS Open(uint32_t desired_access, File** out_file) override {
    *out_file = new MemoryFile(desired_access, this, &data_);
    return X_STATUS_SUCCESS;
  }

 private:
  std::vector<uint8_t> data_;
};

// The entry to read instead of `entry`, or nullptr to read the game's own.
Entry* QualityOverride(Entry* entry) {
  static std::mutex lock;
  static std::unordered_map<Entry*, std::unique_ptr<MemoryEntry>> cache;
  static const auto edits = LoadQualityEdits();
  if (edits.empty() || entry->attributes() & kFileAttributeDirectory) {
    return nullptr;
  }
  std::string name = entry->name();
  for (auto& c : name) {
    c = char(std::tolower(static_cast<unsigned char>(c)));
  }
  if (name != "coalesced.ini") {
    return nullptr;
  }
  std::lock_guard<std::mutex> guard(lock);
  auto it = cache.find(entry);
  if (it != cache.end()) {
    return it->second.get();
  }
  std::unique_ptr<MemoryEntry> result;
  File* file = nullptr;
  if (XSUCCEEDED(entry->Open(FileAccess::kGenericRead | FileAccess::kFileReadData, &file))) {
    std::vector<uint8_t> original(entry->size());
    size_t read = 0;
    X_STATUS status = file->ReadSync(original, 0, &read);
    file->Destroy();
    std::vector<uint8_t> patched;
    if (XSUCCEEDED(status) && read == original.size() && PatchCoalesced(original, patched, edits)) {
      REXFS_INFO("Quality settings applied to {} ({} edits)", entry->path(), edits.size());
      result = std::make_unique<MemoryEntry>(*entry, std::move(patched));
    } else {
      REXFS_WARN("Quality settings not applied to {} (read {} of {})", entry->path(), read,
                 original.size());
    }
  }
  Entry* out = result.get();
  cache.emplace(entry, std::move(result));
  return out;
}

}  // namespace

VirtualFileSystem::VirtualFileSystem() {}

VirtualFileSystem::~VirtualFileSystem() {
  // Delete all devices.
  // This will explode if anyone is still using data from them.
  devices_.clear();
  symlinks_.clear();
}

bool VirtualFileSystem::RegisterDevice(std::unique_ptr<Device> device) {
  auto global_lock = global_critical_region_.Acquire();
  devices_.emplace_back(std::move(device));
  return true;
}

bool VirtualFileSystem::UnregisterDevice(const std::string_view path) {
  auto global_lock = global_critical_region_.Acquire();
  for (auto it = devices_.begin(); it != devices_.end(); ++it) {
    if ((*it)->mount_path() == path) {
      REXFS_DEBUG("Unregistered device: {}", (*it)->mount_path());
      devices_.erase(it);
      return true;
    }
  }
  return false;
}

bool VirtualFileSystem::RegisterSymbolicLink(const std::string_view path,
                                             const std::string_view target) {
  auto global_lock = global_critical_region_.Acquire();
  symlinks_.insert({std::string(path), std::string(target)});
  REXFS_DEBUG("Registered symbolic link: {} => {}", path, target);

  return true;
}

bool VirtualFileSystem::UnregisterSymbolicLink(const std::string_view path) {
  auto global_lock = global_critical_region_.Acquire();
  auto it = std::find_if(symlinks_.cbegin(), symlinks_.cend(), [&](const auto& s) {
    return rex::string::utf8_equal_case(path, s.first);
  });
  if (it == symlinks_.end()) {
    return false;
  }
  REXFS_DEBUG("Unregistered symbolic link: {} => {}", it->first, it->second);

  symlinks_.erase(it);
  return true;
}

bool VirtualFileSystem::FindSymbolicLink(const std::string_view path, std::string& target) {
  auto it = std::find_if(symlinks_.cbegin(), symlinks_.cend(), [&](const auto& s) {
    return rex::string::utf8_starts_with_case(path, s.first);
  });
  if (it == symlinks_.cend()) {
    return false;
  }
  target = (*it).second;
  return true;
}

bool VirtualFileSystem::ResolveSymbolicLink(const std::string_view path, std::string& result) {
  result = path;
  bool was_resolved = false;
  while (true) {
    auto it = std::find_if(symlinks_.cbegin(), symlinks_.cend(), [&](const auto& s) {
      return rex::string::utf8_starts_with_case(result, s.first);
    });
    if (it == symlinks_.cend()) {
      break;
    }
    // Found symlink!
    auto target_path = (*it).second;
    auto relative_path = result.substr((*it).first.size());
    result = target_path + relative_path;
    was_resolved = true;
  }
  return was_resolved;
}

Entry* VirtualFileSystem::ResolvePath(const std::string_view path) {
  auto global_lock = global_critical_region_.Acquire();

  // Resolve relative paths
  auto normalized_path(rex::string::utf8_canonicalize_guest_path(path));

  // Resolve symlinks.
  std::string resolved_path;
  bool had_symlink = ResolveSymbolicLink(normalized_path, resolved_path);
  if (had_symlink) {
    normalized_path = resolved_path;
  }

  // Find the device.
  auto it = std::find_if(devices_.cbegin(), devices_.cend(), [&](const auto& d) {
    return rex::string::utf8_starts_with_case(normalized_path, d->mount_path());
  });
  if (it == devices_.cend()) {
    REXFS_WARN("VFS: '{}' -> [no device]", path);
    // Supress logging the error for ShaderDumpxe:\CompareBackEnds as this is
    // not an actual problem nor something we care about.
    if (path != "ShaderDumpxe:\\CompareBackEnds") {
      REXFS_ERROR("ResolvePath({}) failed - device not found", path);
    }
    return nullptr;
  }

  const auto& device = *it;
  auto relative_path = normalized_path.substr(device->mount_path().size());
  auto* entry = device->ResolvePath(relative_path);

  if (entry) {
    if (had_symlink) {
      REXFS_TRACE("VFS resolved '{}' via symlink '{}' on device '{}' -> '{}'", path,
                  normalized_path, device->mount_path(), entry->absolute_path());
    } else {
      REXFS_TRACE("VFS resolved '{}' on device '{}' -> '{}'", path, device->mount_path(),
                  entry->absolute_path());
    }
  } else {
    if (had_symlink) {
      REXFS_DEBUG("VFS: entry not found for '{}' (via symlink '{}') on device '{}'", path,
                  normalized_path, device->mount_path());
    } else {
      REXFS_DEBUG("VFS: entry not found for '{}' on device '{}'", path, device->mount_path());
    }
  }

  return entry;
}

Entry* VirtualFileSystem::CreatePath(const std::string_view path, uint32_t attributes) {
  // Create all required directories recursively.
  auto path_parts = rex::string::utf8_split_path(path);
  if (path_parts.empty()) {
    return nullptr;
  }
  auto partial_path = std::string(path_parts[0]);
  auto partial_entry = ResolvePath(partial_path);
  if (!partial_entry) {
    return nullptr;
  }
  auto parent_entry = partial_entry;
  for (size_t i = 1; i < path_parts.size() - 1; ++i) {
    partial_path = rex::string::utf8_join_guest_paths(partial_path, path_parts[i]);
    auto child_entry = ResolvePath(partial_path);
    if (!child_entry) {
      child_entry = parent_entry->CreateEntry(path_parts[i], kFileAttributeDirectory);
    }
    if (!child_entry) {
      return nullptr;
    }
    parent_entry = child_entry;
  }
  return parent_entry->CreateEntry(path_parts[path_parts.size() - 1], attributes);
}

bool VirtualFileSystem::DeletePath(const std::string_view path) {
  auto entry = ResolvePath(path);
  if (!entry) {
    return false;
  }
  auto parent = entry->parent();
  if (!parent) {
    // Can't delete root.
    return false;
  }
  return parent->Delete(entry);
}

X_STATUS VirtualFileSystem::OpenFile(Entry* root_entry, const std::string_view path,
                                     FileDisposition creation_disposition, uint32_t desired_access,
                                     bool is_directory, bool is_non_directory, File** out_file,
                                     FileAction* out_action) {
  // TODO(gibbed): should 'is_directory' remain as a bool or should it be
  // flipped to a generic FileAttributeFlags?

  // Cleanup access.
  if (desired_access & FileAccess::kGenericRead) {
    desired_access |= FileAccess::kFileReadData;
  }
  if (desired_access & FileAccess::kGenericWrite) {
    desired_access |= FileAccess::kFileWriteData;
  }
  if (desired_access & FileAccess::kGenericAll) {
    desired_access |= FileAccess::kFileReadData | FileAccess::kFileWriteData;
  }

  // Lookup host device/parent path.
  // If no device or parent, fail.
  Entry* parent_entry = nullptr;
  Entry* entry = nullptr;

  auto base_path = rex::string::utf8_find_base_guest_path(path);
  if (!base_path.empty()) {
    parent_entry = !root_entry ? ResolvePath(base_path) : root_entry->ResolvePath(base_path);
    if (!parent_entry) {
      *out_action = FileAction::kDoesNotExist;
      return X_STATUS_NO_SUCH_FILE;
    }

    auto file_name = rex::string::utf8_find_name_from_guest_path(path);
    entry = parent_entry->GetChild(file_name);
  } else {
    entry = !root_entry ? ResolvePath(path) : root_entry->GetChild(path);
  }

  if (entry) {
    if (entry->attributes() & kFileAttributeDirectory && is_non_directory) {
      return X_STATUS_FILE_IS_A_DIRECTORY;
    }

    // If the cached entry does not exist on host anymore, invalidate it.
    if (parent_entry) {
      const auto* host_path_entry = dynamic_cast<const HostPathEntry*>(parent_entry);
      if (host_path_entry) {
        const auto file_path = host_path_entry->host_path() / rex::to_path(entry->name());
        if (!std::filesystem::exists(file_path)) {
          entry->Delete();
          entry = nullptr;
        }
      }
    }
  }

  // Check if exists (if we need it to), or that it doesn't (if it shouldn't).
  switch (creation_disposition) {
    case FileDisposition::kOpen:
    case FileDisposition::kOverwrite:
      // Must exist.
      if (!entry) {
        *out_action = FileAction::kDoesNotExist;
        return X_STATUS_NO_SUCH_FILE;
      }
      break;
    case FileDisposition::kCreate:
      // Must not exist.
      if (entry) {
        *out_action = FileAction::kExists;
        return X_STATUS_OBJECT_NAME_COLLISION;
      }
      break;
    default:
      // Either way, ok.
      break;
  }

  // Verify permissions.
  bool wants_write =
      desired_access & FileAccess::kFileWriteData || desired_access & FileAccess::kFileAppendData;
  if (wants_write &&
      ((parent_entry && parent_entry->is_read_only()) || (entry && entry->is_read_only()))) {
    // Match Xenia behavior: downgrade to read access instead of failing.
    REXFS_WARN("Attempted to open read-only file/dir for write: {}", path);
    desired_access = FileAccess::kGenericRead | FileAccess::kFileReadData;
  }

  bool created = false;
  if (!entry) {
    // Remember that we are creating this new, instead of replacing.
    created = true;
    *out_action = FileAction::kCreated;
  } else {
    // May need to delete, if it exists.
    switch (creation_disposition) {
      case FileDisposition::kCreate:
        // Shouldn't be possible to hit this.
        assert_always();
        return X_STATUS_ACCESS_DENIED;
      case FileDisposition::kSuperscede:
        // Replace (by delete + recreate).
        if (!entry->Delete()) {
          return X_STATUS_ACCESS_DENIED;
        }
        entry = nullptr;
        *out_action = FileAction::kSuperseded;
        break;
      case FileDisposition::kOpen:
      case FileDisposition::kOpenIf:
        // Normal open.
        *out_action = FileAction::kOpened;
        break;
      case FileDisposition::kOverwrite:
      case FileDisposition::kOverwriteIf:
        // Overwrite by delete + recreate, or truncate if delete fails
        // (host file may be briefly locked by cloud sync, AV, etc.).
        if (entry->Delete()) {
          entry = nullptr;
        } else if (!entry->Truncate()) {
          return X_STATUS_ACCESS_DENIED;
        }
        *out_action = FileAction::kOverwritten;
        break;
    }
  }
  if (!entry) {
    // Create if needed (either new or as a replacement).
    entry = CreatePath(path, !is_directory ? kFileAttributeNormal : kFileAttributeDirectory);
    if (!entry) {
      return X_STATUS_ACCESS_DENIED;
    }
  }

  if (!wants_write && !created) {
    if (Entry* replacement = QualityOverride(entry)) {
      entry = replacement;
    }
  }

  // Open.
  auto result = entry->Open(desired_access, out_file);
  if (XFAILED(result)) {
    *out_action = FileAction::kDoesNotExist;
  }
  return result;
}

}  // namespace rex::filesystem
