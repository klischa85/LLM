#include "gguf_preflight.h"

#include <cstdint>
#include <iostream>
#include <limits>
#include <string>

namespace {

using llama_android::GgufInfo;
using llama_android::MemoryAdmissionOptions;
using llama_android::MemoryAdmissionResult;

int failures = 0;

void check(bool condition, const std::string & name) {
    if (condition) {
        std::cout << "PASS: " << name << "\n";
    } else {
        ++failures;
        std::cerr << "FAIL: " << name << "\n";
    }
}

GgufInfo make_info() {
    GgufInfo info;
    info.architecture = "qwen2moe";
    info.file_size = 11904;
    info.context_length = 128;
    info.embedding_length = 32;
    info.block_count = 1;
    info.feed_forward_length = 32;
    info.vocab_size = 9;
    info.expert_count = 2;
    info.expert_used_count = 1;
    info.expert_feed_forward_length = 32;
    info.expert_shared_feed_forward_length = 32;
    info.head_count = 1;
    info.head_count_kv = 1;
    info.key_length = 32;
    info.value_length = 32;
    info.rope_dimension_count = 32;
    return info;
}

MemoryAdmissionOptions no_reserves() {
    MemoryAdmissionOptions options;
    options.workspace_reserve_bytes = 0;
    options.safety_reserve_bytes = 0;
    return options;
}

MemoryAdmissionResult admit(
    const GgufInfo & info,
    int context,
    const MemoryAdmissionOptions & options
) {
    return llama_android::admit_qwen2moe_memory(
        info, context, std::numeric_limits<uint64_t>::max(), options
    );
}

uint64_t expected_kv_bytes(
    const GgufInfo & info,
    int context,
    uint32_t element_size
) {
    const uint64_t head_elements =
        static_cast<uint64_t>(info.key_length) + info.value_length;
    return static_cast<uint64_t>(context) * info.block_count * head_elements *
           info.head_count_kv * element_size;
}

void expect_estimate(
    const GgufInfo & info,
    int context,
    const MemoryAdmissionOptions & options,
    uint32_t element_size,
    const std::string & name
) {
    const auto result = admit(info, context, options);
    const uint64_t kv = expected_kv_bytes(info, context, element_size);
    const uint64_t estimate = info.file_size + kv;
    check(result.ok && result.context_size == context &&
              result.kv_cache_bytes == kv &&
              result.memory_estimate_bytes == estimate &&
              result.required_bytes == estimate,
          name);
}

} // namespace

int main() {
    const GgufInfo base = make_info();
    const MemoryAdmissionOptions zero = no_reserves();

    expect_estimate(base, 128, zero, 2, "baseline F16 KV-cache estimate");
    const auto base_result = admit(base, 128, zero);

    const auto reserved = admit(base, 128, MemoryAdmissionOptions{});
    check(reserved.ok && reserved.workspace_bytes == 512ULL * 1024 * 1024 &&
              reserved.kv_cache_bytes == 16384 &&
              reserved.memory_estimate_bytes == 805334656ULL,
          "fixture estimate includes model, KV cache, workspace and safety reserves");

    const auto context_64 = admit(base, 64, zero);
    check(context_64.ok && context_64.kv_cache_bytes == 8192 &&
              context_64.memory_estimate_bytes == 20096 &&
              base_result.memory_estimate_bytes - context_64.memory_estimate_bytes == 8192,
          "n_ctx scales KV cache linearly with padded context");

    GgufInfo two_layers = base;
    two_layers.block_count = 2;
    expect_estimate(two_layers, 128, zero, 2, "layer count scales KV cache linearly");
    const auto layers_result = admit(two_layers, 128, zero);
    check(layers_result.memory_estimate_bytes - admit(base, 128, zero).memory_estimate_bytes ==
              16384,
          "one additional layer adds exactly one layer of KV cache");

    // With one attention head, increasing hidden size also increases the
    // default K/V head dimension. Update all related metadata consistently.
    GgufInfo wider = base;
    wider.embedding_length = 64;
    wider.key_length = 64;
    wider.value_length = 64;
    wider.rope_dimension_count = 64;
    expect_estimate(wider, 128, zero, 2,
                    "hidden size scales KV through K/V head dimensions");

    // Keep hidden size and head width fixed while changing only the number of
    // KV heads. Both configurations have valid attention head divisibility.
    GgufInfo kv_base = base;
    kv_base.head_count = 2;
    kv_base.key_length = 16;
    kv_base.value_length = 16;
    kv_base.rope_dimension_count = 16;
    GgufInfo two_kv_heads = kv_base;
    two_kv_heads.head_count_kv = 2;
    expect_estimate(kv_base, 128, zero, 2, "one KV head baseline");
    expect_estimate(two_kv_heads, 128, zero, 2, "two KV heads double KV cache");
    check(admit(two_kv_heads, 128, zero).memory_estimate_bytes -
              admit(kv_base, 128, zero).memory_estimate_bytes == 8192,
          "KV-head count changes estimate by the expected KV increment");

    MemoryAdmissionOptions f32 = zero;
    f32.kv_cache_bytes_per_element = 4;
    expect_estimate(base, 128, f32, 4, "F32 KV cache doubles F16 estimate increment");
    check(admit(base, 128, f32).memory_estimate_bytes -
              admit(base, 128, zero).memory_estimate_bytes == 16384,
          "dtype change has a predictable KV-cache delta");

    MemoryAdmissionOptions invalid = zero;
    invalid.kv_cache_bytes_per_element = 0;
    const auto invalid_result = admit(base, 128, invalid);
    check(!invalid_result.ok && invalid_result.error_code == "E_METADATA_VALUE",
          "zero KV-cache element size is rejected");

    if (failures != 0) {
        std::cerr << failures << " admission test(s) failed\n";
        return 1;
    }
    std::cout << "All GGUF admission tests passed\n";
    return 0;
}
