#pragma once

#include <algorithm>
#include <cstddef>

namespace llama_android {

// Keep the historical 32-token output reserve on normal contexts, but never
// force a 64-token prompt into a smaller context. The actual context returned
// by llama_n_ctx() already includes llama.cpp's context padding.
inline int prompt_token_limit(int context_tokens) {
    if (context_tokens <= 0) return 0;
    return std::max(1, context_tokens - 32);
}

// Bound the requested output by the tokens left after prompt decoding. This
// is an additional guard alongside the generation loop's n_cur < n_ctx check;
// it also makes the effective limit explicit for small contexts.
inline int generation_token_limit(
    int context_tokens,
    size_t prompt_tokens,
    int requested_tokens
) {
    if (context_tokens <= 0 || requested_tokens <= 0 ||
        prompt_tokens >= static_cast<size_t>(context_tokens)) {
        return 0;
    }
    const int remaining = context_tokens - static_cast<int>(prompt_tokens);
    return std::min(requested_tokens, remaining);
}

} // namespace llama_android
