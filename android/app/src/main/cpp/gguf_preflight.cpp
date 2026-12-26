#include "gguf_preflight.h"

#include "ggml.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <initializer_list>
#include <limits>
#include <unordered_set>
#include <utility>
#include <sys/stat.h>
#include <unistd.h>

namespace llama_android {
namespace {

constexpr uint64_t kMaxMetadataEntries = 65536;
constexpr uint64_t kMaxTensorEntries = 65536;
constexpr uint64_t kMaxStringBytes = 64 * 1024;
constexpr uint64_t kMaxKeyBytes = 1024;
constexpr uint64_t kMaxArrayElements = 1000000;
constexpr uint32_t kDefaultAlignment = 32;
constexpr uint32_t kMaxLayers = 512;   // LLAMA_MAX_LAYERS in b3600
constexpr uint32_t kMaxExperts = 160;  // LLAMA_MAX_EXPERTS in b3600
constexpr uint32_t kMinBatchSize = 32; // GGML_KQ_MASK_PAD in b3600

PreflightResult make_error(const std::string & code, const std::string & message) {
    PreflightResult result;
    result.ok = false;
    result.error_code = code;
    result.error_message = message;
    return result;
}

bool fail_validation(
    const std::string & code,
    const std::string & message,
    std::string & error_code,
    std::string & error_message
) {
    error_code = code;
    error_message = message;
    return false;
}

bool add_u64(uint64_t a, uint64_t b, uint64_t & out) {
    if (a > std::numeric_limits<uint64_t>::max() - b) return false;
    out = a + b;
    return true;
}

bool mul_u64(uint64_t a, uint64_t b, uint64_t & out) {
    if (a != 0 && b > std::numeric_limits<uint64_t>::max() / a) return false;
    out = a * b;
    return true;
}

bool align_u64(uint64_t value, uint32_t alignment, uint64_t & out) {
    if (alignment == 0) return false;
    const uint64_t mask = static_cast<uint64_t>(alignment) - 1;
    // GGUF alignment is a power of two in files produced by the converter.
    // Accept other positive values as well, using division rather than a mask.
    if ((alignment & (alignment - 1)) == 0) {
        if (value > std::numeric_limits<uint64_t>::max() - mask) return false;
        out = (value + mask) & ~mask;
        return true;
    }
    const uint64_t remainder = value % alignment;
    if (remainder == 0) {
        out = value;
        return true;
    }
    return add_u64(value, alignment - remainder, out);
}

bool gguf_scalar_size(uint32_t type, uint64_t & size) {
    switch (type) {
        case GGUF_TYPE_UINT8:
        case GGUF_TYPE_INT8:
        case GGUF_TYPE_BOOL:
            size = 1;
            return true;
        case GGUF_TYPE_UINT16:
        case GGUF_TYPE_INT16:
            size = 2;
            return true;
        case GGUF_TYPE_UINT32:
        case GGUF_TYPE_INT32:
        case GGUF_TYPE_FLOAT32:
            size = 4;
            return true;
        case GGUF_TYPE_UINT64:
        case GGUF_TYPE_INT64:
        case GGUF_TYPE_FLOAT64:
            size = 8;
            return true;
        default:
            return false;
    }
}

bool ggml_type_info(uint32_t type, uint64_t & block_size, uint64_t & type_size) {
    if (type >= static_cast<uint32_t>(GGML_TYPE_COUNT)) return false;
    const int64_t block = ggml_blck_size(static_cast<enum ggml_type>(type));
    const size_t size = ggml_type_size(static_cast<enum ggml_type>(type));
    if (block <= 0 || size == 0) return false;
    block_size = static_cast<uint64_t>(block);
    type_size = static_cast<uint64_t>(size);
    return true;
}

bool is_expert_metadata_key(const std::string & key) {
    if (key == "expert_count" || key == "expert_used_count") return true;
    const auto ends_with = [&](const std::string & suffix) {
        return key.size() >= suffix.size() &&
               key.compare(key.size() - suffix.size(), suffix.size(), suffix) == 0;
    };
    return ends_with(".expert_count") || ends_with(".expert_used_count");
}

bool is_known_unsupported_moe_architecture(const std::string & architecture) {
    static const std::unordered_set<std::string> names = {
        "granite", "olmoe", "deepseek", "deepseek2", "deepseek_v2",
        "qwen3moe", "qwen3_moe", "mixtral"
    };
    return names.find(architecture) != names.end() ||
           (architecture.find("moe") != std::string::npos && architecture != "qwen2moe");
}

bool relevant_metadata_key(const std::string & key) {
    if (is_expert_metadata_key(key)) return true;
    static const std::unordered_set<std::string> keys = {
        "general.architecture",
        "general.alignment",
        "split.count",
        "split.no",
        "qwen2moe.context_length",
        "qwen2moe.embedding_length",
        "qwen2moe.block_count",
        "qwen2moe.feed_forward_length",
        "qwen2moe.vocab_size",
        "qwen2moe.expert_count",
        "qwen2moe.expert_used_count",
        "qwen2moe.expert_feed_forward_length",
        "qwen2moe.expert_shared_feed_forward_length",
        "qwen2moe.attention.head_count",
        "qwen2moe.attention.head_count_kv",
        "qwen2moe.attention.key_length",
        "qwen2moe.attention.value_length",
        "qwen2moe.rope.dimension_count"
    };
    return keys.find(key) != keys.end();
}

struct MetadataValue {
    uint32_t type = 0;
    bool is_array = false;
    uint64_t unsigned_value = 0;
    int64_t signed_value = 0;
    std::string string_value;
};

using MetadataValues = std::unordered_map<std::string, MetadataValue>;

class GgufReader {
public:
    GgufReader(
        FILE * file,
        uint64_t size,
        const std::atomic<bool> * cancel_requested = nullptr
    ) : file_(file), size_(size), cancel_requested_(cancel_requested) {}

    uint64_t position() const { return position_; }
    uint64_t remaining() const { return position_ <= size_ ? size_ - position_ : 0; }
    const std::string & error_code() const { return error_code_; }
    const std::string & error_message() const { return error_message_; }

    bool read_bytes(void * destination, size_t size) {
        if (cancel_requested_ != nullptr && cancel_requested_->load(std::memory_order_relaxed)) {
            return fail("E_CANCELLED", "GGUF inspection was cancelled");
        }
        if (size > remaining()) return fail("E_GGUF_TRUNCATED", "GGUF file is truncated");
        if (size != 0 && fread(destination, 1, size, file_) != size) {
            return fail("E_GGUF_TRUNCATED", "GGUF file is truncated");
        }
        position_ += size;
        return true;
    }

    bool skip(uint64_t size) {
        if (cancel_requested_ != nullptr && cancel_requested_->load(std::memory_order_relaxed)) {
            return fail("E_CANCELLED", "GGUF inspection was cancelled");
        }
        if (size > remaining()) return fail("E_GGUF_TRUNCATED", "GGUF file is truncated");
        if (size > static_cast<uint64_t>(std::numeric_limits<off_t>::max())) {
            return fail("E_GGUF_INVALID", "GGUF offset is too large");
        }
        if (size != 0 && fseeko(file_, static_cast<off_t>(size), SEEK_CUR) != 0) {
            return fail("E_GGUF_INVALID", "GGUF file is not seekable");
        }
        position_ += size;
        return true;
    }

    bool seek(uint64_t position) {
        if (cancel_requested_ != nullptr && cancel_requested_->load(std::memory_order_relaxed)) {
            return fail("E_CANCELLED", "GGUF inspection was cancelled");
        }
        if (position > size_) return fail("E_GGUF_TRUNCATED", "GGUF file is truncated");
        if (position > static_cast<uint64_t>(std::numeric_limits<off_t>::max())) {
            return fail("E_GGUF_INVALID", "GGUF offset is too large");
        }
        if (fseeko(file_, static_cast<off_t>(position), SEEK_SET) != 0) {
            return fail("E_GGUF_INVALID", "GGUF file is not seekable");
        }
        position_ = position;
        return true;
    }

    bool read_u32(uint32_t & value) {
        uint8_t bytes[4];
        if (!read_bytes(bytes, sizeof(bytes))) return false;
        value = static_cast<uint32_t>(bytes[0]) |
                (static_cast<uint32_t>(bytes[1]) << 8) |
                (static_cast<uint32_t>(bytes[2]) << 16) |
                (static_cast<uint32_t>(bytes[3]) << 24);
        return true;
    }

    bool read_u64(uint64_t & value) {
        uint8_t bytes[8];
        if (!read_bytes(bytes, sizeof(bytes))) return false;
        value = 0;
        for (int i = 0; i < 8; ++i) {
            value |= static_cast<uint64_t>(bytes[i]) << (8 * i);
        }
        return true;
    }

    bool read_string(std::string & value, bool capture, uint64_t max_capture = kMaxStringBytes) {
        uint64_t length = 0;
        if (!read_u64(length)) return false;
        if (length > remaining()) return fail("E_GGUF_TRUNCATED", "GGUF string is truncated");
        if (!capture) return skip(length);
        if (length > max_capture) return fail("E_GGUF_INVALID", "GGUF string is too large");
        value.assign(static_cast<size_t>(length), '\0');
        if (length != 0 && !read_bytes(&value[0], static_cast<size_t>(length))) return false;
        return true;
    }

private:
    bool fail(const std::string & code, const std::string & message) {
        if (error_code_.empty()) {
            error_code_ = code;
            error_message_ = message;
        }
        return false;
    }

    FILE * file_;
    uint64_t size_;
    const std::atomic<bool> * cancel_requested_ = nullptr;
    uint64_t position_ = 0;
    std::string error_code_;
    std::string error_message_;
};

bool read_unsigned_value(GgufReader & reader, uint32_t type, MetadataValue & value) {
    uint8_t bytes[8] = {};
    uint64_t size = 0;
    if (!gguf_scalar_size(type, size)) return false;
    if (!reader.read_bytes(bytes, static_cast<size_t>(size))) return false;
    value.unsigned_value = 0;
    for (size_t i = 0; i < size; ++i) {
        value.unsigned_value |= static_cast<uint64_t>(bytes[i]) << (8 * i);
    }
    return true;
}

bool read_signed_value(GgufReader & reader, uint32_t type, MetadataValue & value) {
    uint8_t bytes[8] = {};
    uint64_t size = 0;
    if (!gguf_scalar_size(type, size)) return false;
    if (!reader.read_bytes(bytes, static_cast<size_t>(size))) return false;
    uint64_t raw = 0;
    for (size_t i = 0; i < size; ++i) {
        raw |= static_cast<uint64_t>(bytes[i]) << (8 * i);
    }
    if (size < 8 && (raw & (1ULL << (size * 8 - 1))) != 0) {
        raw |= (~0ULL) << (size * 8);
    }
    value.signed_value = static_cast<int64_t>(raw);
    return true;
}

bool skip_array(GgufReader & reader, uint32_t element_type, uint64_t count) {
    if (element_type >= static_cast<uint32_t>(GGUF_TYPE_COUNT) ||
        element_type == GGUF_TYPE_ARRAY || count > kMaxArrayElements) {
        return false;
    }
    if (element_type == GGUF_TYPE_STRING) {
        for (uint64_t i = 0; i < count; ++i) {
            uint64_t length = 0;
            if (!reader.read_u64(length) || !reader.skip(length)) return false;
        }
        return true;
    }
    uint64_t element_size = 0;
    if (!gguf_scalar_size(element_type, element_size)) return false;
    if (count > reader.remaining() / element_size) {
        return false;
    }
    return reader.skip(count * element_size);
}

bool read_metadata_value(
    GgufReader & reader,
    const std::string & key,
    bool capture,
    MetadataValues & values
) {
    uint32_t type = 0;
    if (!reader.read_u32(type) || type >= static_cast<uint32_t>(GGUF_TYPE_COUNT)) {
        return false;
    }

    MetadataValue value;
    value.type = type;
    if (type == GGUF_TYPE_STRING) {
        std::string string_value;
        if (!reader.read_string(string_value, capture)) return false;
        if (capture) value.string_value = std::move(string_value);
    } else if (type == GGUF_TYPE_ARRAY) {
        uint32_t element_type = 0;
        uint64_t count = 0;
        if (!reader.read_u32(element_type) || !reader.read_u64(count)) return false;
        if (capture) value.is_array = true;
        if (!skip_array(reader, element_type, count)) {
            return false;
        }
    } else {
        uint64_t size = 0;
        if (!gguf_scalar_size(type, size)) return false;
        if (capture) {
            const bool is_signed = type == GGUF_TYPE_INT8 || type == GGUF_TYPE_INT16 ||
                                   type == GGUF_TYPE_INT32 || type == GGUF_TYPE_INT64;
            const bool ok = is_signed ? read_signed_value(reader, type, value)
                                      : read_unsigned_value(reader, type, value);
            if (!ok) return false;
        } else if (!reader.skip(size)) {
            return false;
        }
    }

    if (capture) values[key] = std::move(value);
    return true;
}

bool metadata_u32(
    const MetadataValues & values,
    const std::string & key,
    bool required,
    uint32_t & output,
    bool & present,
    std::string & error_code,
    std::string & error_message
) {
    const auto it = values.find(key);
    present = it != values.end();
    if (!present) {
        if (required) {
            return fail_validation("E_METADATA_MISSING", "Required GGUF metadata is missing", error_code, error_message);
        }
        return true;
    }
    const MetadataValue & value = it->second;
    if (value.is_array) {
        return fail_validation("E_METADATA_TYPE", "GGUF metadata must be scalar", error_code, error_message);
    }

    uint64_t number = 0;
    switch (value.type) {
        case GGUF_TYPE_UINT8:
        case GGUF_TYPE_UINT16:
        case GGUF_TYPE_UINT32:
        case GGUF_TYPE_UINT64:
            number = value.unsigned_value;
            break;
        case GGUF_TYPE_INT8:
        case GGUF_TYPE_INT16:
        case GGUF_TYPE_INT32:
        case GGUF_TYPE_INT64:
            if (value.signed_value < 0) {
                return fail_validation("E_METADATA_VALUE", "GGUF metadata is negative", error_code, error_message);
            }
            number = static_cast<uint64_t>(value.signed_value);
            break;
        default:
            return fail_validation("E_METADATA_TYPE", "GGUF metadata has wrong type", error_code, error_message);
    }
    if (number > std::numeric_limits<uint32_t>::max()) {
        return fail_validation("E_METADATA_VALUE", "GGUF metadata is too large", error_code, error_message);
    }
    output = static_cast<uint32_t>(number);
    return true;
}

bool metadata_string(
    const MetadataValues & values,
    const std::string & key,
    std::string & output,
    std::string & error_code,
    std::string & error_message
) {
    const auto it = values.find(key);
    if (it == values.end()) {
        return fail_validation("E_METADATA_MISSING", "GGUF architecture is missing", error_code, error_message);
    }
    if (it->second.is_array || it->second.type != GGUF_TYPE_STRING) {
        return fail_validation("E_METADATA_TYPE", "GGUF architecture has wrong type", error_code, error_message);
    }
    output = it->second.string_value;
    if (output.empty() || output.size() > 64 ||
        !std::all_of(output.begin(), output.end(), [](unsigned char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                   (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
        })) {
        return fail_validation("E_METADATA_VALUE", "GGUF architecture is invalid", error_code, error_message);
    }
    return true;
}

bool cancelled(const std::atomic<bool> * cancel_requested) {
    return cancel_requested != nullptr && cancel_requested->load(std::memory_order_relaxed);
}

} // namespace

PreflightResult inspect_gguf(const std::string & path, const std::atomic<bool> * cancel_requested) {
    if (path.empty()) return make_error("E_GGUF_OPEN", "GGUF path is empty");
    if (cancelled(cancel_requested)) return make_error("E_CANCELLED", "GGUF inspection was cancelled");

    FILE * raw_file = fopen(path.c_str(), "rb");
    if (raw_file == nullptr) return make_error("E_GGUF_OPEN", "Unable to open GGUF file");
    struct stat st {};
    if (fstat(fileno(raw_file), &st) != 0 || st.st_size < 0) {
        fclose(raw_file);
        return make_error("E_GGUF_OPEN", "Unable to determine GGUF file size");
    }
    const uint64_t file_size = static_cast<uint64_t>(st.st_size);
    GgufReader reader(raw_file, file_size, cancel_requested);

    auto finish_with_reader_error = [&]() {
        const std::string code = reader.error_code().empty() ? "E_GGUF_INVALID" : reader.error_code();
        const std::string message = reader.error_message().empty() ? "Invalid GGUF file" : reader.error_message();
        fclose(raw_file);
        return make_error(code, message);
    };

    char magic[4] = {};
    uint32_t version = 0;
    uint64_t tensor_count = 0;
    uint64_t metadata_count = 0;
    if (!reader.read_bytes(magic, sizeof(magic)) ||
        !reader.read_u32(version) ||
        !reader.read_u64(tensor_count) ||
        !reader.read_u64(metadata_count)) {
        return finish_with_reader_error();
    }
    if (std::memcmp(magic, "GGUF", 4) != 0) {
        fclose(raw_file);
        return make_error("E_GGUF_INVALID", "Invalid GGUF magic");
    }
    if (version != 2 && version != 3) {
        fclose(raw_file);
        return make_error("E_GGUF_UNSUPPORTED", "Unsupported GGUF version");
    }
    if (tensor_count > kMaxTensorEntries || metadata_count > kMaxMetadataEntries) {
        fclose(raw_file);
        return make_error("E_GGUF_INVALID", "GGUF entry count is too large");
    }

    MetadataValues values;
    std::unordered_set<std::string> seen_keys;
    for (uint64_t i = 0; i < metadata_count; ++i) {
        if ((i & 255) == 0 && cancelled(cancel_requested)) {
            fclose(raw_file);
            return make_error("E_CANCELLED", "GGUF inspection was cancelled");
        }
        std::string key;
        uint32_t type = 0;
        // Read the key and type here so duplicates and malformed values are
        // rejected without calling upstream asserting getters.
        if (!reader.read_string(key, true, kMaxKeyBytes) || !reader.read_u32(type)) {
            return finish_with_reader_error();
        }
        if (type >= static_cast<uint32_t>(GGUF_TYPE_COUNT) || !seen_keys.insert(key).second) {
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "Invalid or duplicate GGUF metadata key");
        }
        // read_metadata_value expects to read the type itself. Rewind the
        // four-byte type field and let it perform the complete checked read.
        if (!reader.seek(reader.position() - 4)) return finish_with_reader_error();
        if (!read_metadata_value(reader, key, relevant_metadata_key(key), values)) {
            if (!reader.error_code().empty()) return finish_with_reader_error();
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "Invalid GGUF metadata value");
        }
    }

    uint32_t alignment = kDefaultAlignment;
    bool present = false;
    std::string error_code;
    std::string error_message;
    if (!metadata_u32(values, "general.alignment", false, alignment, present, error_code, error_message) ||
        alignment == 0 || alignment > 1024 * 1024 || (alignment & (alignment - 1)) != 0) {
        fclose(raw_file);
        return make_error(error_code.empty() ? "E_METADATA_VALUE" : error_code,
                          error_code.empty() ? "Invalid GGUF alignment" : error_message);
    }

    std::unordered_map<std::string, GgufTensorInfo> tensors;
    uint64_t tensor_data_bytes = 0;
    for (uint64_t i = 0; i < tensor_count; ++i) {
        if ((i & 255) == 0 && cancelled(cancel_requested)) {
            fclose(raw_file);
            return make_error("E_CANCELLED", "GGUF inspection was cancelled");
        }
        std::string name;
        GgufTensorInfo tensor;
        uint32_t n_dims = 0;
        if (!reader.read_string(name, true, kMaxKeyBytes) || !reader.read_u32(n_dims) ||
            n_dims == 0 || n_dims > 4) {
            if (!reader.error_code().empty()) return finish_with_reader_error();
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "Invalid GGUF tensor descriptor");
        }
        tensor.n_dims = n_dims;
        uint64_t elements = 1;
        for (uint32_t d = 0; d < n_dims; ++d) {
            uint64_t dimension = 0;
            if (!reader.read_u64(dimension) || dimension == 0 ||
                dimension > static_cast<uint64_t>(std::numeric_limits<int64_t>::max()) ||
                !mul_u64(elements, dimension, elements)) {
                if (!reader.error_code().empty()) return finish_with_reader_error();
                fclose(raw_file);
                return make_error("E_GGUF_INVALID", "Invalid GGUF tensor dimensions");
            }
            tensor.ne[d] = dimension;
        }
        if (elements > static_cast<uint64_t>(std::numeric_limits<int64_t>::max())) {
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "GGUF tensor is too large");
        }
        if (!reader.read_u32(tensor.type) || !reader.read_u64(tensor.offset)) {
            return finish_with_reader_error();
        }
        if (tensor.offset % alignment != 0) {
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "GGUF tensor data offset is not aligned");
        }
        uint64_t block_size = 0;
        uint64_t type_size = 0;
        if (!ggml_type_info(tensor.type, block_size, type_size) || elements % block_size != 0) {
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "Unsupported GGUF tensor type or shape");
        }
        const uint64_t blocks = elements / block_size;
        if (!mul_u64(blocks, type_size, tensor.bytes) ||
            !add_u64(tensor_data_bytes, tensor.bytes, tensor_data_bytes) ||
            !tensors.emplace(name, tensor).second) {
            fclose(raw_file);
            return make_error("E_GGUF_INVALID", "Invalid or duplicate GGUF tensor");
        }
    }

    uint64_t data_offset = 0;
    if (!align_u64(reader.position(), alignment, data_offset) || data_offset > file_size) {
        fclose(raw_file);
        return make_error("E_GGUF_TRUNCATED", "GGUF data section is truncated");
    }
    if (!reader.seek(data_offset)) return finish_with_reader_error();

    for (const auto & entry : tensors) {
        const GgufTensorInfo & tensor = entry.second;
        if (tensor.offset > file_size - data_offset ||
            tensor.bytes > file_size - data_offset - tensor.offset) {
            fclose(raw_file);
            return make_error("E_GGUF_TRUNCATED", "GGUF tensor data is truncated");
        }
    }
    if (tensor_data_bytes > file_size - data_offset) {
        fclose(raw_file);
        return make_error("E_GGUF_TRUNCATED", "GGUF tensor data is truncated");
    }
    if (cancelled(cancel_requested)) {
        fclose(raw_file);
        return make_error("E_CANCELLED", "GGUF inspection was cancelled");
    }
    fclose(raw_file);

    PreflightResult result;
    result.ok = true;
    result.error_code = "NONE";
    result.info.file_size = file_size;
    result.info.data_offset = data_offset;
    result.info.tensor_data_bytes = tensor_data_bytes;
    result.info.tensor_count = tensors.size();
    result.info.tensors = std::move(tensors);

    if (!metadata_string(values, "general.architecture", result.info.architecture, error_code, error_message)) {
        result.ok = false;
        result.error_code = error_code;
        result.error_message = error_message;
        return result;
    }

    for (const auto & entry : values) {
        if (is_expert_metadata_key(entry.first)) result.info.has_moe_metadata = true;
    }

    // Enabling the local path must not silently enable another MoE
    // architecture through the legacy loader. Ordinary dense GGUF files retain
    // their existing path; only qwen2moe receives MoE validation/admission.
    if (result.info.architecture != "qwen2moe" &&
        (result.info.has_moe_metadata ||
         is_known_unsupported_moe_architecture(result.info.architecture))) {
        result.ok = false;
        result.error_code = "E_ARCH_UNSUPPORTED";
        result.error_message = "Only qwen2moe MoE is supported by this MVP";
        return result;
    }

    // Dense architectures keep their existing loader path. Only qwen2moe
    // requires the MoE-specific keys and tensor layout below.
    if (result.info.architecture != "qwen2moe") {
        if (!metadata_u32(values, "split.count", false, result.info.split_count,
                          result.info.has_split_count, error_code, error_message) ||
            !metadata_u32(values, "split.no", false, result.info.split_no,
                          result.info.has_split_no, error_code, error_message)) {
            result.ok = false;
            result.error_code = error_code;
            result.error_message = error_message;
        }
        return result;
    }

    auto read_field = [&](const char * key, uint32_t & field, bool required, bool & present_field) -> bool {
        return metadata_u32(values, key, required, field, present_field, error_code, error_message);
    };
    bool dummy = false;
    if (!read_field("qwen2moe.context_length", result.info.context_length, true, dummy) ||
        !read_field("qwen2moe.embedding_length", result.info.embedding_length, true, dummy) ||
        !read_field("qwen2moe.block_count", result.info.block_count, true, dummy) ||
        !read_field("qwen2moe.feed_forward_length", result.info.feed_forward_length, true, dummy) ||
        !read_field("qwen2moe.vocab_size", result.info.vocab_size, false, result.info.has_vocab_size) ||
        !read_field("qwen2moe.expert_count", result.info.expert_count, true, dummy) ||
        !read_field("qwen2moe.expert_used_count", result.info.expert_used_count, true, result.info.has_expert_used_count) ||
        !read_field("qwen2moe.expert_feed_forward_length", result.info.expert_feed_forward_length, false, result.info.has_expert_feed_forward_length) ||
        !read_field("qwen2moe.expert_shared_feed_forward_length", result.info.expert_shared_feed_forward_length, false, result.info.has_expert_shared_feed_forward_length) ||
        !read_field("qwen2moe.attention.head_count", result.info.head_count, true, dummy) ||
        !read_field("qwen2moe.attention.head_count_kv", result.info.head_count_kv, false, result.info.has_head_count_kv) ||
        !read_field("qwen2moe.attention.key_length", result.info.key_length, false, result.info.has_key_length) ||
        !read_field("qwen2moe.attention.value_length", result.info.value_length, false, result.info.has_value_length) ||
        !read_field("qwen2moe.rope.dimension_count", result.info.rope_dimension_count, false, result.info.has_rope_dimension_count) ||
        !read_field("split.count", result.info.split_count, false, result.info.has_split_count) ||
        !read_field("split.no", result.info.split_no, false, result.info.has_split_no)) {
        result.ok = false;
        result.error_code = error_code;
        result.error_message = error_message;
        return result;
    }
    return result;
}

bool validate_qwen2moe(
    GgufInfo & info,
    std::string & error_code,
    std::string & error_message
) {
    error_code.clear();
    error_message.clear();
    if (info.architecture != "qwen2moe") {
        return fail_validation("E_ARCH_UNSUPPORTED", "Only qwen2moe MoE is supported by this MVP", error_code, error_message);
    }
    if ((info.has_split_count && info.split_count != 1) ||
        (info.has_split_no && info.split_no != 0)) {
        return fail_validation("E_GGUF_SHARDED", "Sharded GGUF is not supported by this MVP", error_code, error_message);
    }
    if (info.block_count == 0 || info.block_count > kMaxLayers ||
        info.embedding_length == 0 || info.feed_forward_length == 0 ||
        info.context_length == 0 || info.head_count == 0) {
        return fail_validation("E_METADATA_VALUE", "Invalid qwen2moe dimensions", error_code, error_message);
    }
    if (info.expert_count == 0 || info.expert_count > kMaxExperts ||
        !info.has_expert_used_count || info.expert_used_count == 0 ||
        info.expert_used_count > info.expert_count) {
        return fail_validation("E_TOP_K_INVALID", "Invalid expert_count or top_k metadata", error_code, error_message);
    }
    if ((info.has_vocab_size && info.vocab_size == 0) ||
        (info.has_head_count_kv && info.head_count_kv == 0) ||
        (info.has_key_length && info.key_length == 0) ||
        (info.has_value_length && info.value_length == 0) ||
        (info.has_rope_dimension_count && info.rope_dimension_count == 0) ||
        (info.has_expert_feed_forward_length && info.expert_feed_forward_length == 0) ||
        (info.has_expert_shared_feed_forward_length && info.expert_shared_feed_forward_length == 0)) {
        return fail_validation("E_METADATA_VALUE", "GGUF metadata contains zero dimensions", error_code, error_message);
    }

    if (!info.has_head_count_kv) info.head_count_kv = info.head_count;
    if (info.head_count_kv > info.head_count || info.head_count % info.head_count_kv != 0) {
        return fail_validation("E_METADATA_VALUE", "Invalid attention head counts", error_code, error_message);
    }
    if (info.embedding_length % info.head_count != 0) {
        return fail_validation("E_METADATA_VALUE", "Invalid embedding and head dimensions", error_code, error_message);
    }
    const uint32_t default_head_length = info.embedding_length / info.head_count;
    // Match llama.cpp b3600 exactly: each missing key/value/RoPE dimension is
    // derived independently from embedding_length / head_count. In particular,
    // an explicit key length does not become the default value length.
    if (!info.has_key_length) info.key_length = default_head_length;
    if (!info.has_value_length) info.value_length = default_head_length;
    if (!info.has_rope_dimension_count) info.rope_dimension_count = info.key_length;

    // build_qwen2moe() in b3600 asserts that key, value and RoPE head widths
    // are equal. Reject those files here instead of letting a malformed GGUF
    // abort the Android process during graph construction. The Q width must
    // also match the embedding width used by the upstream Q projection.
    const uint64_t q_width = static_cast<uint64_t>(info.head_count) * info.key_length;
    const uint64_t k_width = static_cast<uint64_t>(info.head_count_kv) * info.key_length;
    const uint64_t v_width = static_cast<uint64_t>(info.head_count_kv) * info.value_length;
    if (info.key_length == 0 || info.value_length == 0 || info.rope_dimension_count == 0 ||
        info.key_length != info.value_length || info.rope_dimension_count != info.key_length ||
        (info.rope_dimension_count % 2) != 0 ||
        q_width != info.embedding_length || k_width > std::numeric_limits<uint32_t>::max() ||
        v_width > std::numeric_limits<uint32_t>::max()) {
        return fail_validation("E_METADATA_VALUE", "Unsupported qwen2moe attention dimensions", error_code, error_message);
    }

    if (!info.has_expert_feed_forward_length) {
        // b3600 uses integer division for the legacy metadata fallback.
        info.expert_feed_forward_length = info.feed_forward_length / info.expert_used_count;
    }
    if (!info.has_expert_shared_feed_forward_length) {
        info.expert_shared_feed_forward_length = info.feed_forward_length;
    }
    if (info.expert_feed_forward_length == 0 || info.expert_shared_feed_forward_length == 0) {
        return fail_validation("E_METADATA_VALUE", "Invalid expert feed-forward dimensions", error_code, error_message);
    }

    const auto token_it = info.tensors.find("token_embd.weight");
    if (token_it == info.tensors.end()) {
        return fail_validation("E_TENSOR_MISSING", "Required token embedding tensor is missing", error_code, error_message);
    }
    const GgufTensorInfo & token = token_it->second;
    if (token.ne[0] != info.embedding_length || token.ne[1] == 0 ||
        token.ne[1] > std::numeric_limits<uint32_t>::max()) {
        return fail_validation("E_TENSOR_SHAPE", "Invalid token embedding shape", error_code, error_message);
    }
    const uint32_t vocab_size = static_cast<uint32_t>(token.ne[1]);
    if (info.has_vocab_size && info.vocab_size != vocab_size) {
        return fail_validation("E_TENSOR_SHAPE", "Vocabulary metadata and tensor shape differ", error_code, error_message);
    }
    info.vocab_size = vocab_size;

    std::unordered_set<std::string> expected_tensors;
    auto expect_tensor = [&](const std::string & name,
                             std::initializer_list<uint64_t> dimensions,
                             bool require_f32 = false) -> bool {
        expected_tensors.insert(name);
        const auto it = info.tensors.find(name);
        if (it == info.tensors.end()) {
            return fail_validation("E_TENSOR_MISSING", "Required GGUF tensor is missing", error_code, error_message);
        }
        const GgufTensorInfo & tensor = it->second;
        size_t index = 0;
        for (uint64_t expected : dimensions) {
            if (index >= tensor.ne.size() || tensor.ne[index] != expected) {
                return fail_validation("E_TENSOR_SHAPE", "GGUF tensor has wrong dimensions", error_code, error_message);
            }
            ++index;
        }
        for (; index < tensor.ne.size(); ++index) {
            if (tensor.ne[index] != 1) {
                return fail_validation("E_TENSOR_SHAPE", "GGUF tensor has wrong dimensions", error_code, error_message);
            }
        }
        if (require_f32 && tensor.type != static_cast<uint32_t>(GGML_TYPE_F32)) {
            return fail_validation("E_TENSOR_TYPE", "GGUF tensor must use F32", error_code, error_message);
        }
        return true;
    };
    const uint64_t n_embd = info.embedding_length;
    const uint64_t n_ff_exp = info.expert_feed_forward_length;
    const uint64_t n_ff_shexp = info.expert_shared_feed_forward_length;
    const uint64_t n_expert = info.expert_count;
    const uint64_t n_head_kv = info.head_count_kv;
    const uint64_t n_embd_k_gqa = n_head_kv * info.key_length;
    const uint64_t n_embd_v_gqa = n_head_kv * info.value_length;

    if (!expect_tensor("token_embd.weight", {n_embd, vocab_size}) ||
        !expect_tensor("output_norm.weight", {n_embd}, true) ||
        !expect_tensor("output.weight", {n_embd, vocab_size})) {
        return false;
    }

    for (uint32_t layer = 0; layer < info.block_count; ++layer) {
        const std::string prefix = "blk." + std::to_string(layer) + ".";
        if (!expect_tensor(prefix + "attn_norm.weight", {n_embd}, true) ||
            !expect_tensor(prefix + "attn_q.weight", {n_embd, n_embd}) ||
            !expect_tensor(prefix + "attn_k.weight", {n_embd, n_embd_k_gqa}) ||
            !expect_tensor(prefix + "attn_v.weight", {n_embd, n_embd_v_gqa}) ||
            !expect_tensor(prefix + "attn_output.weight", {n_embd, n_embd}) ||
            !expect_tensor(prefix + "ffn_norm.weight", {n_embd}, true) ||
            !expect_tensor(prefix + "ffn_gate_inp.weight", {n_embd, n_expert}, true) ||
            !expect_tensor(prefix + "ffn_gate_exps.weight", {n_embd, n_ff_exp, n_expert}) ||
            !expect_tensor(prefix + "ffn_down_exps.weight", {n_ff_exp, n_embd, n_expert}) ||
            !expect_tensor(prefix + "ffn_up_exps.weight", {n_embd, n_ff_exp, n_expert}) ||
            !expect_tensor(prefix + "ffn_gate_inp_shexp.weight", {n_embd}, true) ||
            !expect_tensor(prefix + "ffn_gate_shexp.weight", {n_embd, n_ff_shexp}) ||
            !expect_tensor(prefix + "ffn_down_shexp.weight", {n_ff_shexp, n_embd}) ||
            !expect_tensor(prefix + "ffn_up_shexp.weight", {n_embd, n_ff_shexp})) {
            return false;
        }
        // Despite the upstream "optional bias tensors" comment, this branch
        // passes no TENSOR_NOT_REQUIRED flag: all three biases are required.
        if (!expect_tensor(prefix + "attn_q.bias", {n_embd}) ||
            !expect_tensor(prefix + "attn_k.bias", {n_embd_k_gqa}) ||
            !expect_tensor(prefix + "attn_v.bias", {n_embd_v_gqa})) {
            return false;
        }
    }

    // This check is deliberately before llama_load_model_from_file: b3600's
    // ggml_top_k asserts when router width < k and ggml_abort then aborts the
    // whole process. The router shape above makes its width equal expert_count.
    if (info.expert_used_count > info.expert_count) {
        return fail_validation("E_TOP_K_INVALID", "top_k exceeds router width", error_code, error_message);
    }
    // llama_model_loader::done_getting_tensors() rejects any tensor that the
    // architecture did not request. Reject those files here rather than
    // accepting a GGUF that is guaranteed to fail later with a count mismatch.
    for (const auto & entry : info.tensors) {
        if (expected_tensors.find(entry.first) == expected_tensors.end()) {
            return fail_validation("E_TENSOR_UNEXPECTED", "Unexpected tensor in qwen2moe GGUF", error_code, error_message);
        }
    }
    return true;
}

MemoryAdmissionResult admit_qwen2moe_memory(
    const GgufInfo & info,
    int requested_context,
    uint64_t available_ram_bytes,
    const MemoryAdmissionOptions & options
) {
    MemoryAdmissionResult result;
    result.available_ram_bytes = available_ram_bytes;
    result.workspace_bytes = options.workspace_reserve_bytes;
    if (available_ram_bytes == 0) {
        result.error_code = "E_MEMORY_UNKNOWN";
        result.error_message = "Available RAM is unknown";
        return result;
    }
    if (options.kv_cache_bytes_per_element == 0) {
        result.error_code = "E_METADATA_VALUE";
        result.error_message = "KV-cache element size must be nonzero";
        return result;
    }
    if (info.block_count == 0 || info.head_count_kv == 0 || info.key_length == 0 ||
        info.value_length == 0 || info.context_length < 32 || info.file_size == 0) {
        result.error_code = "E_METADATA_VALUE";
        result.error_message = "Cannot estimate KV cache from invalid metadata";
        return result;
    }

    const uint64_t head_dimension_sum =
        static_cast<uint64_t>(info.key_length) + info.value_length;
    // K and V each have head_count_kv * head_dimension elements per token.
    // The final multiplier is the dtype size, not an additional K/V factor:
    // key_length + value_length already accounts for both tensors.
    uint64_t kv_bytes_per_token_per_layer = 0;
    if (!mul_u64(head_dimension_sum, info.head_count_kv, kv_bytes_per_token_per_layer) ||
        !mul_u64(kv_bytes_per_token_per_layer, options.kv_cache_bytes_per_element,
                 kv_bytes_per_token_per_layer)) {
        result.error_code = "E_MEMORY_ESTIMATE_OVERFLOW";
        result.error_message = "KV cache size overflows the admission estimate";
        return result;
    }

    std::vector<int> candidates;
    const int train_context = static_cast<int>(std::min<uint32_t>(info.context_length, INT32_MAX));
    int requested = requested_context > 0 ? requested_context : 4096;
    requested = std::min(requested, train_context);
    if (requested < 32) {
        result.error_code = "E_MEMORY_INSUFFICIENT";
        result.error_message = "Requested context is below the minimum supported size";
        return result;
    }
    uint64_t requested_padded = ((static_cast<uint64_t>(requested) + 31) / 32) * 32;
    // Do not round a context above the training context. This matters for
    // small synthetic/model-specific context lengths as well as real GGUFs.
    if (requested_padded > static_cast<uint64_t>(train_context)) {
        requested_padded = (static_cast<uint64_t>(requested) / 32) * 32;
    }
    if (requested_padded >= 32 && requested_padded <= static_cast<uint64_t>(INT32_MAX)) {
        candidates.push_back(static_cast<int>(requested_padded));
    }
    const int fallbacks[] = {4096, 2048, 1024, 512, 256, 128, 64, 32};
    for (int candidate : fallbacks) {
        if (candidate >= requested) continue;
        const uint64_t padded = ((static_cast<uint64_t>(candidate) + 31) / 32) * 32;
        if (padded < 32 || padded > static_cast<uint64_t>(INT32_MAX)) continue;
        const int rounded = static_cast<int>(padded);
        if (std::find(candidates.begin(), candidates.end(), rounded) == candidates.end()) {
            candidates.push_back(rounded);
        }
    }
    if (candidates.empty()) {
        result.error_code = "E_MEMORY_INSUFFICIENT";
        result.error_message = "No valid context size is available";
        return result;
    }
    result.context_candidates = candidates;

    uint64_t best_required = std::numeric_limits<uint64_t>::max();
    bool saw_valid_estimate = false;
    for (int context : candidates) {
        // Use the actual K/V head dimensions, dtype element size and padded
        // context used by the context allocator.
        uint64_t kv_bytes = 0;
        if (!mul_u64(kv_bytes_per_token_per_layer, static_cast<uint64_t>(context), kv_bytes) ||
            !mul_u64(kv_bytes, info.block_count, kv_bytes)) {
            continue;
        }
        uint64_t required = 0;
        if (!add_u64(info.file_size, kv_bytes, required) ||
            !add_u64(required, options.workspace_reserve_bytes, required) ||
            !add_u64(required, options.safety_reserve_bytes, required)) {
            continue;
        }
        saw_valid_estimate = true;
        if (required <= available_ram_bytes) {
            result.ok = true;
            result.error_code = "NONE";
            result.context_size = context;
            const uint32_t batch_cap = options.max_batch_size == 0
                ? kMinBatchSize : options.max_batch_size;
            // llama.cpp caps causal batch to the padded context and then
            // raises values below GGML_KQ_MASK_PAD to 32. Mirror both steps so
            // the value passed to llama_new_context_with_model is the value
            // the engine will actually use.
            result.batch_size = static_cast<int>(std::max<uint64_t>(kMinBatchSize,
                std::min<uint64_t>(batch_cap, static_cast<uint64_t>(context))));
            result.kv_cache_bytes = kv_bytes;
            result.memory_estimate_bytes = required;
            result.required_bytes = required;
            return result;
        }
        best_required = std::min(best_required, required);
    }

    if (!saw_valid_estimate) {
        result.error_code = "E_MEMORY_ESTIMATE_OVERFLOW";
        result.error_message = "Model, KV cache and reserves overflow the admission estimate";
        return result;
    }
    result.error_code = "E_MEMORY_INSUFFICIENT";
    result.error_message = "Model, KV cache and reserves exceed available RAM";
    result.required_bytes = best_required == std::numeric_limits<uint64_t>::max() ? 0 : best_required;
    return result;
}

} // namespace llama_android
