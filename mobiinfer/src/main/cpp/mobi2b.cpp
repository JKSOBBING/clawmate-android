#include "ggml.h"
#include "llama.h"
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>
#include <functional>

namespace {
enum Encoding { Float, Half, Embedding, Group128 };
struct Tensor {
    Encoding encoding;
    int64_t source, scales, destination, elements;
};
constexpr Tensor layout[] = {
#include "mobi2b-layout.inc"
};
constexpr int chunk = 65536;
void read_at(std::ifstream & f, int64_t offset, void * out, size_t bytes) {
    f.seekg(offset);
    if (!f.read(static_cast<char *>(out), bytes)) throw std::runtime_error("无法读取 Mobi 2B 权重");
}
}

// The caller validates all input hashes and writes the metadata to a private temporary file.
// Preserve float norms. Decode each language matrix from its shipped representation, then use
// MobiInfer's own quantizer to produce blocks supported by the Hexagon text kernels.
void prepare_mobi2b(const std::string & root, const std::string & temp, const std::function<bool()> & active) {
    std::ifstream weights(root + "/llm.mnn.weight", std::ios::binary);
    std::ifstream embedding(root + "/embeddings_bf16.bin", std::ios::binary);
    std::fstream out(temp, std::ios::binary | std::ios::out | std::ios::in);
    if (!weights || !embedding || !out) throw std::runtime_error("无法打开 Mobi 2B 模型文件");
    llama_backend_init();
    std::vector<float> values(chunk), scales(2 * chunk / 128);
    std::vector<uint8_t> indices(chunk), packed(chunk / 32 * 34);
    std::vector<ggml_fp16_t> half(chunk);
    std::vector<ggml_bf16_t> bf16(chunk);
    for (const auto & t : layout) {
        out.seekp(t.destination);
        for (int64_t first = 0; first < t.elements; first += chunk) {
            if (!active()) return;
            const int n = static_cast<int>(std::min<int64_t>(chunk, t.elements - first));
            if (t.encoding == Float) {
                read_at(weights, t.source + 4 * first, values.data(), n * 4);
                out.write(reinterpret_cast<const char *>(values.data()), n * 4);
            } else {
                if (t.encoding == Embedding) {
                    read_at(embedding, t.source + 2 * first, bf16.data(), n * 2);
                    ggml_bf16_to_fp32_row(bf16.data(), values.data(), n);
                } else if (t.encoding == Half) {
                    read_at(weights, t.source + 2 * first, half.data(), n * 2);
                    ggml_fp16_to_fp32_row(half.data(), values.data(), n);
                } else {
                    read_at(weights, t.source + first, indices.data(), n);
                    read_at(weights, t.scales + first / 128 * 8, scales.data(), n / 128 * 8);
                    for (int i = 0; i < n; ++i) {
                        const int group = i / 128 * 2;
                        values[i] = (int(indices[i]) - 128) * scales[group + 1] + scales[group];
                    }
                }
                const auto bytes = ggml_quantize_chunk(GGML_TYPE_Q8_0, values.data(), packed.data(), 0, 1, n, nullptr);
                out.write(reinterpret_cast<const char *>(packed.data()), bytes);
            }
            if (!out) throw std::runtime_error("写入 Mobi 2B 模型失败，请检查可用存储空间");
        }
    }
    out.close();
    if (!out) throw std::runtime_error("无法保存 Mobi 2B 的 GGUF 缓存");
}
