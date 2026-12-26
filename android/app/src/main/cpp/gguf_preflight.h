#pragma once

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace llama_android {

// Only metadata and tensor descriptors are read. Tensor data is never mapped or
// allocated by the preflight code.
struct GgufTensorInfo {
    std::array<uint64_t, 4> ne{1, 1, 1, 1};
    uint32_t n_dims = 0;
    uint32_t type = 0;
    uint64_t offset = 0;
    uint64_t bytes = 0;
};

struct GgufInfo {
    std::string architecture;
    bool has_moe_metadata = false;
    uint64_t file_size = 0;
    uint64_t data_offset = 0;
    uint64_t tensor_data_bytes = 0;
    size_t tensor_count = 0;
    std::unordered_map<std::string, GgufTensorInfo> tensors;

    uint32_t context_length = 0;
    uint32_t embedding_length = 0;
    uint32_t block_count = 0;
    uint32_t feed_forward_length = 0;
    uint32_t vocab_size = 0;
    bool has_vocab_size = false;

    uint32_t expert_count = 0;
    uint32_t expert_used_count = 0;
    bool has_expert_used_count = false;
    uint32_t expert_feed_forward_length = 0;
    uint32_t expert_shared_feed_forward_length = 0;
    bool has_expert_feed_forward_length = false;
    bool has_expert_shared_feed_forward_length = false;

    uint32_t head_count = 0;
    uint32_t head_count_kv = 0;
    bool has_head_count_kv = false;
    uint32_t key_length = 0;
    bool has_key_length = false;
    uint32_t value_length = 0;
    bool has_value_length = false;
    uint32_t rope_dimension_count = 0;
    bool has_rope_dimension_count = false;

    uint32_t split_count = 1;
    uint32_t split_no = 0;
    bool has_split_count = false;
    bool has_split_no = false;
};

struct PreflightResult {
    bool ok = false;
    std::string error_code = "E_GGUF_INVALID";
    std::string error_message;
    GgufInfo info;
};

struct MemoryAdmissionOptions {
    // These are reserves, not a claim about a hard RSS limit. mmap and upstream
    // readahead can still change actual residency.
    uint64_t workspace_reserve_bytes = 512ULL * 1024 * 1024;
    uint64_t safety_reserve_bytes = 256ULL * 1024 * 1024;
    uint32_t max_batch_size = 512;
    // Bytes per element in the K and V cache. The default matches the
    // b3600 CPU context used by the Android loader (type_k/type_v = F16).
    // Callers that select another context dtype must pass its element size.
    uint32_t kv_cache_bytes_per_element = 2;
};

struct MemoryAdmissionResult {
    bool ok = false;
    std::string error_code = "E_MEMORY_INSUFFICIENT";
    std::string error_message;
    int context_size = 0;
    int batch_size = 0;
    uint64_t kv_cache_bytes = 0;
    uint64_t workspace_bytes = 0;
    uint64_t memory_estimate_bytes = 0;
    uint64_t required_bytes = 0;
    uint64_t available_ram_bytes = 0;
    std::vector<int> context_candidates;
};

// Parses GGUF v2/v3 with checked offsets and lengths. The parser does not call
// upstream GGUF getters, several of which assert on malformed input.
PreflightResult inspect_gguf(
    const std::string & path,
    const std::atomic<bool> * cancel_requested = nullptr
);

// Validates the exact qwen2moe layout expected by llama.cpp b3600. No router,
// MoE FFN, or KV-cache implementation is changed here.
bool validate_qwen2moe(
    GgufInfo & info,
    std::string & error_code,
    std::string & error_message
);

// Selects a context that fits a conservative memory budget. available_ram_bytes
// must come from the device (for example ActivityManager.MemoryInfo.availMem).
MemoryAdmissionResult admit_qwen2moe_memory(
    const GgufInfo & info,
    int requested_context,
    uint64_t available_ram_bytes,
    const MemoryAdmissionOptions & options = {}
);

} // namespace llama_android
