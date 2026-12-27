#pragma once

#include "gguf_preflight.h"

#include "ggml.h"

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>
#include <unistd.h>

namespace gguf_test_fixtures {

using llama_android::GgufInfo;
using llama_android::MemoryAdmissionOptions;
using llama_android::PreflightResult;

struct Bytes {
    std::vector<uint8_t> data;

    void u32(uint32_t value) {
        for (int i = 0; i < 4; ++i) data.push_back(static_cast<uint8_t>(value >> (8 * i)));
    }
    void u64(uint64_t value) {
        for (int i = 0; i < 8; ++i) data.push_back(static_cast<uint8_t>(value >> (8 * i)));
    }
    void string(const std::string & value) {
        u64(value.size());
        data.insert(data.end(), value.begin(), value.end());
    }
    void raw(const std::vector<uint8_t> & other) {
        data.insert(data.end(), other.begin(), other.end());
    }
    void pad(uint32_t alignment) {
        while (data.size() % alignment != 0) data.push_back(0);
    }
};

struct TensorDesc {
    std::string name;
    std::vector<uint64_t> dims;
    uint32_t type = GGML_TYPE_F32;
    uint64_t offset = 0;
    uint64_t bytes = 0;
};

struct FixtureOptions {
    std::string architecture = "qwen2moe";
    uint32_t expert_count = 2;
    uint32_t top_k = 1;
    bool include_top_k = true;
    bool include_expert_count = true;
    bool include_generic_expert_metadata = false;
    std::string omit_tensor;
    bool wrong_shape = false;
    uint32_t router_type = GGML_TYPE_F32;
    bool architecture_as_u32 = false;
    uint32_t split_count = 1;
    bool truncate = false;
    bool misaligned_tensor_offset = false;
    bool dense = false;
};

uint64_t align_up(uint64_t value, uint32_t alignment) {
    return ((value + alignment - 1) / alignment) * alignment;
}

std::string write_fixture(const FixtureOptions & options) {
    static int sequence = 0;
    const std::string path = "/tmp/llama_android_gguf_test_" +
                             std::to_string(getpid()) + "_" + std::to_string(sequence++) + ".gguf";

    if (options.dense) {
        Bytes metadata;
        metadata.string("general.architecture");
        metadata.u32(GGUF_TYPE_STRING);
        metadata.string(options.architecture);
        metadata.string("general.alignment");
        metadata.u32(GGUF_TYPE_UINT32);
        metadata.u32(32);

        Bytes output;
        output.raw({'G', 'G', 'U', 'F'});
        output.u32(3);
        output.u64(0);
        output.u64(2);
        output.raw(metadata.data);
        output.pad(32);
        std::ofstream stream(path, std::ios::binary);
        stream.write(reinterpret_cast<const char *>(output.data.data()), output.data.size());
        return path;
    }

    constexpr uint64_t n_embd = 4;
    constexpr uint64_t n_ff = 8;
    constexpr uint64_t n_expert = 2;
    constexpr uint64_t vocab = 4;
    std::vector<TensorDesc> tensors = {
        {"token_embd.weight", {n_embd, vocab}},
        {"output_norm.weight", {n_embd}},
        {"output.weight", {n_embd, vocab}},
        {"blk.0.attn_norm.weight", {n_embd}},
        {"blk.0.attn_q.weight", {n_embd, n_embd}},
        {"blk.0.attn_k.weight", {n_embd, 2}},
        {"blk.0.attn_v.weight", {n_embd, 2}},
        // b3600's Qwen2MoE branch creates these without TENSOR_NOT_REQUIRED.
        {"blk.0.attn_q.bias", {n_embd}},
        {"blk.0.attn_k.bias", {2}},
        {"blk.0.attn_v.bias", {2}},
        {"blk.0.attn_output.weight", {n_embd, n_embd}},
        {"blk.0.ffn_norm.weight", {n_embd}},
        {"blk.0.ffn_gate_inp.weight", {n_embd, n_expert}},
        {"blk.0.ffn_gate_exps.weight", {n_embd, n_ff, n_expert}},
        {"blk.0.ffn_down_exps.weight", {n_ff, n_embd, n_expert}},
        {"blk.0.ffn_up_exps.weight", {n_embd, n_ff, n_expert}},
        {"blk.0.ffn_gate_inp_shexp.weight", {n_embd}},
        {"blk.0.ffn_gate_shexp.weight", {n_embd, n_ff}},
        {"blk.0.ffn_down_shexp.weight", {n_ff, n_embd}},
        {"blk.0.ffn_up_shexp.weight", {n_embd, n_ff}}
    };

    tensors.erase(std::remove_if(tensors.begin(), tensors.end(), [&](const TensorDesc & tensor) {
        return tensor.name == options.omit_tensor;
    }), tensors.end());

    for (auto & tensor : tensors) {
        if (options.wrong_shape && tensor.name == "blk.0.ffn_gate_exps.weight") {
            tensor.dims = {n_embd, n_ff + 1, n_expert};
        }
        if (tensor.name == "blk.0.ffn_gate_inp.weight") tensor.type = options.router_type;
        uint64_t elements = 1;
        for (uint64_t dimension : tensor.dims) elements *= dimension;
        tensor.bytes = elements * 4; // all test tensors use a four-byte type or are replaced below
        if (tensor.type == GGML_TYPE_F16) tensor.bytes = elements * 2;
        tensor.offset = 0;
    }

    uint64_t next_offset = 0;
    for (auto & tensor : tensors) {
        tensor.offset = next_offset;
        if (options.misaligned_tensor_offset && tensor.name == "blk.0.attn_q.weight") {
            tensor.offset += 1;
        }
        next_offset = align_up(next_offset + tensor.bytes, 32);
    }

    if (options.architecture_as_u32) {
        // Keep the key but give architecture the wrong scalar type.
    }

    Bytes metadata;
    auto string_kv = [&](const std::string & key, const std::string & value) {
        metadata.string(key);
        metadata.u32(GGUF_TYPE_STRING);
        metadata.string(value);
    };
    auto u32_kv = [&](const std::string & key, uint32_t value) {
        metadata.string(key);
        metadata.u32(GGUF_TYPE_UINT32);
        metadata.u32(value);
    };

    metadata.string("general.architecture");
    metadata.u32(options.architecture_as_u32 ? GGUF_TYPE_UINT32 : GGUF_TYPE_STRING);
    if (options.architecture_as_u32) metadata.u32(7);
    else metadata.string(options.architecture);
    u32_kv("general.alignment", 32);
    u32_kv("qwen2moe.context_length", 128);
    u32_kv("qwen2moe.embedding_length", n_embd);
    u32_kv("qwen2moe.block_count", 1);
    u32_kv("qwen2moe.feed_forward_length", n_ff);
    u32_kv("qwen2moe.vocab_size", vocab);
    if (options.include_expert_count) u32_kv("qwen2moe.expert_count", options.expert_count);
    if (options.include_top_k) u32_kv("qwen2moe.expert_used_count", options.top_k);
    u32_kv("qwen2moe.expert_feed_forward_length", n_ff);
    u32_kv("qwen2moe.expert_shared_feed_forward_length", n_ff);
    u32_kv("qwen2moe.attention.head_count", 2);
    u32_kv("qwen2moe.attention.head_count_kv", 1);
    u32_kv("qwen2moe.attention.key_length", 2);
    u32_kv("qwen2moe.attention.value_length", 2);
    u32_kv("qwen2moe.rope.dimension_count", 2);
    u32_kv("split.count", options.split_count);
    if (options.include_generic_expert_metadata) {
        u32_kv(options.architecture + ".expert_count", options.expert_count);
    }

    Bytes tensor_infos;
    for (const auto & tensor : tensors) {
        tensor_infos.string(tensor.name);
        tensor_infos.u32(tensor.dims.size());
        for (uint64_t dimension : tensor.dims) tensor_infos.u64(dimension);
        tensor_infos.u32(tensor.type);
        tensor_infos.u64(tensor.offset);
    }

    Bytes output;
    output.raw({'G', 'G', 'U', 'F'});
    output.u32(3);
    output.u64(tensors.size());
    output.u64(15 + (options.include_expert_count ? 1 : 0) +
               (options.include_top_k ? 1 : 0) +
               (options.include_generic_expert_metadata ? 1 : 0));
    output.raw(metadata.data);
    output.raw(tensor_infos.data);
    output.pad(32);
    output.data.resize(output.data.size() + next_offset, 0);

    if (options.truncate && !output.data.empty()) output.data.pop_back();
    std::ofstream stream(path, std::ios::binary);
    stream.write(reinterpret_cast<const char *>(output.data.data()), output.data.size());
    return path;
}


} // namespace gguf_test_fixtures
