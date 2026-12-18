# Third-Party Notices

Freezer 的源代码以 PolyForm Noncommercial 1.0.0 许可证发布（见 `LICENSE`）；该许可仅适用于本项目代码，不改变仓库中随附或分发的第三方组件各自的许可证，主要包括：

| 组件 | 位置 | 许可证 |
| --- | --- | --- |
| SheetJS Community Edition (`xlsx.full.min.js`) | `deploy-package/xlsx.full.min.js`、`deploy-package/docker/xlsx.full.min.js` | Apache-2.0 |
| ONNX Runtime Web (WASM / JS) | `deploy-package/docker/i18n/mt/vendor/ort-wasm-simd-threaded.jsep.*`、`transformers.min.js` | MIT；许可与第三方声明见同目录 `ONNXRUNTIME-LICENSE.txt`、`ONNXRUNTIME-THIRD-PARTY-NOTICES.txt` |
| Transformers.js | `deploy-package/docker/i18n/mt/vendor/transformers.min.js` | Apache-2.0；见 `TRANSFORMERS-LICENSE.txt` |
| `Xenova/opus-mt-zh-en` 本地翻译模型（由 Helsinki-NLP OPUS-MT 转换的 ONNX 量化版本） | `deploy-package/docker/i18n/mt/models/Xenova/opus-mt-zh-en/` | 上游模型卡标注为 CC-BY-4.0；再分发时请保留署名并查阅上游模型页 |

说明：

- 上述第三方文件按原样随项目分发，未修改其许可声明。
- `deploy-package/docker/i18n/mt/vendor/` 保留了 ONNX Runtime 与 Transformers.js 的完整许可与声明文本。
- 如果重新打包或再分发镜像，请一并保留本文件及 `vendor/` 下的许可文件。
- Android 客户端使用 Kotlin、Jetpack Compose、Room、DataStore、OkHttp、kotlinx.serialization 等开源库，其许可证以 Gradle 依赖声明为准。
