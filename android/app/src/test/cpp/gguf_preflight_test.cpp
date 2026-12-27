#include "gguf_test_fixtures.h"

#include <iostream>
#include <limits>

namespace {

using namespace gguf_test_fixtures;
using llama_android::GgufInfo;
using llama_android::GgufTensorInfo;
using llama_android::MemoryAdmissionOptions;
using llama_android::MemoryAdmissionResult;
using llama_android::PreflightResult;

int failures = 0;

void check(bool condition, const std::string & name) {
    if (!condition) {
        ++failures;
        std::cerr << "FAIL: " << name << "\n";
    } else {
        std::cout << "PASS: " << name << "\n";
    }
}

void check_code(const PreflightResult & result, const std::string & code, const std::string & name) {
    check(!result.ok && result.error_code == code,
          name + " (expected " + code + ", got " + result.error_code + ")");
}

void remove_file(const std::string & path) {
    std::remove(path.c_str());
}

std::vector<uint8_t> read_file_bytes(const std::string & path) {
    std::ifstream stream(path, std::ios::binary | std::ios::ate);
    const std::streamoff size = stream.tellg();
    std::vector<uint8_t> data(size > 0 ? static_cast<size_t>(size) : 0);
    stream.seekg(0);
    if (!data.empty()) stream.read(reinterpret_cast<char *>(data.data()), size);
    return data;
}

void write_file_bytes(const std::string & path, const std::vector<uint8_t> & data) {
    std::ofstream stream(path, std::ios::binary | std::ios::trunc);
    if (!data.empty()) {
        stream.write(reinterpret_cast<const char *>(data.data()), data.size());
    }
}

void set_kv_width(GgufInfo & info, uint64_t width) {
    for (auto & entry : info.tensors) {
        if (entry.first == "blk.0.attn_k.weight" || entry.first == "blk.0.attn_v.weight") {
            entry.second.ne[1] = width;
        }
    }
}

} // namespace

int main() {
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        check(result.ok, "valid qwen2moe GGUF passes structural preflight");
        if (result.ok) {
            std::string code;
            std::string message;
            check(llama_android::validate_qwen2moe(result.info, code, message),
                  "valid qwen2moe tensor layout passes validation");
            check(result.info.expert_count == 2 && result.info.expert_used_count == 1,
                  "expert_count and top_k come from GGUF metadata");
        }
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.has_key_length = false;
        result.info.key_length = 0;
        result.info.has_value_length = false;
        result.info.value_length = 0;
        result.info.has_rope_dimension_count = false;
        result.info.rope_dimension_count = 0;
        std::string code;
        std::string message;
        check(llama_android::validate_qwen2moe(result.info, code, message) &&
              result.info.key_length == 2 && result.info.value_length == 2 &&
              result.info.rope_dimension_count == 2,
              "missing attention dimensions use b3600 defaults");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.has_key_length = true;
        result.info.key_length = 1;
        result.info.has_value_length = true;
        result.info.value_length = 1;
        result.info.has_rope_dimension_count = true;
        result.info.rope_dimension_count = 1;
        set_kv_width(result.info, 1);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_METADATA_VALUE",
              "b3600 head-dimension invariants reject unsafe metadata");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.has_key_length = true;
        result.info.key_length = 1;
        result.info.has_value_length = false;
        result.info.value_length = 0;
        result.info.has_rope_dimension_count = false;
        result.info.rope_dimension_count = 0;
        set_kv_width(result.info, 1);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_METADATA_VALUE",
              "missing value length does not inherit an explicit key length");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        GgufInfo fallback = result.info;
        fallback.feed_forward_length = 10;
        fallback.expert_count = 3;
        fallback.expert_used_count = 3;
        fallback.has_expert_feed_forward_length = false;
        fallback.expert_feed_forward_length = 0;
        fallback.tensors["blk.0.ffn_gate_inp.weight"].ne[1] = 3;
        fallback.tensors["blk.0.ffn_gate_exps.weight"].ne[1] = 3;
        fallback.tensors["blk.0.ffn_gate_exps.weight"].ne[2] = 3;
        fallback.tensors["blk.0.ffn_down_exps.weight"].ne[0] = 3;
        fallback.tensors["blk.0.ffn_down_exps.weight"].ne[2] = 3;
        fallback.tensors["blk.0.ffn_up_exps.weight"].ne[1] = 3;
        fallback.tensors["blk.0.ffn_up_exps.weight"].ne[2] = 3;
        std::string code;
        std::string message;
        check(llama_android::validate_qwen2moe(fallback, code, message) &&
              fallback.expert_feed_forward_length == 3,
              "missing expert width uses b3600 integer-division fallback");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        GgufTensorInfo bias;
        bias.n_dims = 1;
        bias.ne[0] = 4;
        bias.type = GGML_TYPE_F32;
        result.info.tensors["blk.0.attn_q.bias"] = bias;
        bias.ne[0] = 2;
        result.info.tensors["blk.0.attn_k.bias"] = bias;
        result.info.tensors["blk.0.attn_v.bias"] = bias;
        std::string code;
        std::string message;
        check(llama_android::validate_qwen2moe(result.info, code, message),
              "valid required attention biases are accepted");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        GgufTensorInfo bias;
        bias.n_dims = 1;
        bias.ne[0] = 3;
        bias.type = GGML_TYPE_F32;
        result.info.tensors["blk.0.attn_q.bias"] = bias;
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_SHAPE",
              "wrong required attention-bias shape is rejected");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.tensors.erase("blk.0.attn_k.bias");
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_MISSING",
              "b3600 requires every Q/K/V attention bias");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.tensors["blk.0.ffn_gate.0.weight"] = GgufTensorInfo{};
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_UNEXPECTED",
              "split-expert names are not valid for b3600 qwen2moe");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.tensors["unexpected.weight"] = GgufTensorInfo{};
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_UNEXPECTED",
              "unexpected tensors cannot pass the final loader count check");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        result.info.embedding_length = 1;
        result.info.head_count = 1;
        result.info.head_count_kv = 1;
        result.info.key_length = 1;
        result.info.value_length = 1;
        result.info.rope_dimension_count = 1;
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_METADATA_VALUE",
              "odd RoPE head width is rejected before graph execution");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.top_k = 0;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TOP_K_INVALID", "zero top_k is rejected before model load");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.top_k = 3;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TOP_K_INVALID", "top_k greater than expert_count is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.include_top_k = false;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_METADATA_MISSING",
                   "missing expert_used_count has no default");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.include_expert_count = false;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_METADATA_MISSING",
                   "missing expert_count has no default");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.wrong_shape = true;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_SHAPE", "wrong merged-expert shape is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.omit_tensor = "blk.0.ffn_up_exps.weight";
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_MISSING", "missing required expert tensor is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.router_type = GGML_TYPE_F16;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_TENSOR_TYPE", "quantized/float16 router is rejected by MVP type policy");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.architecture_as_u32 = true;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_METADATA_TYPE",
                   "wrong architecture metadata type is rejected");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        auto bytes = read_file_bytes(path);
        bytes[0] = 'X';
        write_file_bytes(path, bytes);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_INVALID",
                   "bad GGUF magic is rejected");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        auto bytes = read_file_bytes(path);
        bytes[4] = 99;
        std::fill(bytes.begin() + 5, bytes.begin() + 8, 0);
        write_file_bytes(path, bytes);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_UNSUPPORTED",
                   "unsupported GGUF version is rejected");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        auto bytes = read_file_bytes(path);
        std::fill(bytes.begin() + 8, bytes.begin() + 16, 0xFF);
        write_file_bytes(path, bytes);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_INVALID",
                   "unbounded tensor count is rejected before allocation");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        auto bytes = read_file_bytes(path);
        bytes.resize(4);
        write_file_bytes(path, bytes);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_TRUNCATED",
                   "truncated GGUF header is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.router_type = 999;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_INVALID",
                   "unknown tensor type is rejected without calling ggml");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.misaligned_tensor_offset = true;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_INVALID",
                   "misaligned tensor data offset is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.truncate = true;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_GGUF_TRUNCATED",
                   "truncated tensor data is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.split_count = 2;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && !llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_GGUF_SHARDED", "sharded qwen2moe file is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.architecture = "llama";
        options.dense = true;
        const std::string path = write_fixture(options);
        PreflightResult result = llama_android::inspect_gguf(path);
        check(result.ok && result.info.architecture == "llama",
              "dense architecture does not require qwen2moe metadata");
        std::string code;
        std::string message;
        check(!llama_android::validate_qwen2moe(result.info, code, message) &&
              code == "E_ARCH_UNSUPPORTED",
              "dense passthrough is not misclassified as qwen2moe");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.architecture = "deepseek";
        options.dense = true;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_ARCH_UNSUPPORTED",
                   "known non-MVP MoE architecture is rejected");
        remove_file(path);
    }
    {
        FixtureOptions options;
        options.architecture = "llama";
        options.include_generic_expert_metadata = true;
        const std::string path = write_fixture(options);
        check_code(llama_android::inspect_gguf(path), "E_ARCH_UNSUPPORTED",
                   "generic expert metadata cannot enable another MoE architecture");
        remove_file(path);
    }
    {
        std::atomic<bool> cancel(true);
        const std::string path = write_fixture({});
        check_code(llama_android::inspect_gguf(path, &cancel), "E_CANCELLED",
                   "cancellation is reported during preflight");
        remove_file(path);
    }
    {
        const std::string path = write_fixture({});
        PreflightResult result = llama_android::inspect_gguf(path);
        std::string code;
        std::string message;
        check(result.ok && llama_android::validate_qwen2moe(result.info, code, message),
              "memory fixture is valid");
        MemoryAdmissionOptions options;
        options.workspace_reserve_bytes = 0;
        options.safety_reserve_bytes = 0;
        const uint64_t kv_at_64 = 64ULL * 8;
        auto admission = llama_android::admit_qwen2moe_memory(
            result.info, 128, result.info.file_size + kv_at_64, options);
        check(admission.ok && admission.context_size == 64 && admission.kv_cache_bytes == kv_at_64,
              "memory admission selects a smaller context and reports KV bytes");
        auto unknown = llama_android::admit_qwen2moe_memory(result.info, 128, 0, options);
        check(!unknown.ok && unknown.error_code == "E_MEMORY_UNKNOWN",
              "unknown available RAM is not treated as unlimited");
        auto insufficient = llama_android::admit_qwen2moe_memory(
            result.info, 128, result.info.file_size, options);
        check(!insufficient.ok && insufficient.error_code == "E_MEMORY_INSUFFICIENT",
              "insufficient RAM is rejected");
        {
            GgufInfo overflowing = result.info;
            overflowing.block_count = std::numeric_limits<uint32_t>::max();
            overflowing.head_count_kv = std::numeric_limits<uint32_t>::max();
            overflowing.key_length = std::numeric_limits<uint32_t>::max();
            overflowing.value_length = std::numeric_limits<uint32_t>::max();
            MemoryAdmissionResult overflow = llama_android::admit_qwen2moe_memory(
                overflowing, 1024, 4ULL * 1024ULL * 1024ULL * 1024ULL);
            check(!overflow.ok && overflow.error_code == "E_MEMORY_ESTIMATE_OVERFLOW",
                  "admission arithmetic cannot silently overflow on malformed dimensions");
        }

        auto padded = llama_android::admit_qwen2moe_memory(
            result.info, 33, result.info.file_size + kv_at_64, options);
        check(padded.ok && padded.context_size == 64 && padded.batch_size == 64 &&
              padded.kv_cache_bytes == kv_at_64,
              "context admission uses the padded allocation size");

        MemoryAdmissionOptions small_batch_options;
        small_batch_options.workspace_reserve_bytes = 0;
        small_batch_options.safety_reserve_bytes = 0;
        small_batch_options.max_batch_size = 1;
        auto minimum_batch = llama_android::admit_qwen2moe_memory(
            result.info, 32, result.info.file_size + 32ULL * 8, small_batch_options);
        check(minimum_batch.ok && minimum_batch.context_size == 32 &&
              minimum_batch.batch_size == 32,
              "batch admission preserves b3600's 32-token minimum");
        remove_file(path);
    }

    if (failures != 0) {
        std::cerr << failures << " test(s) failed\n";
        return 1;
    }
    std::cout << "All GGUF preflight tests passed\n";
    return 0;
}
