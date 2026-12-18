# Freezer 中英文适配

`messages.js` 是 Windows、Docker 和独立 Web 入口共用的中英文目录。`catalogs.zh` 和 `catalogs.en` 使用相同的消息键和 `{name}` 占位符。英文单数使用可选的 `_one` 条目，其余数量使用 `_other` 或基础条目。`desktop` 和 `desktopBindings` 只存放桌面端有差异的文本和绑定。

新增界面文案时，在两种语言的目录中定义键。静态元素可以使用 `data-l10n`、`data-l10n-title`、`data-l10n-placeholder`、`data-l10n-label` 或 `data-l10n-alt`。包含图标或输入框的标签可用 `data-l10n-text` 翻译直属文本。动态视图通过 `t(key, {name, count})` 翻译句式，实际值按所在渲染上下文转义。语言切换仅影响显示，样本、文件夹和容器的原始记录保持不变。

## 自动翻译动态内容

选择 English 后，页面自动翻译文件夹、容器、冰箱、温区、层架、样本和显示备注等动态中文。显式英文名称优先。控件输入、记录原值、搜索索引和导出仍使用原数据。切回中文时，页面立即恢复原文。

`freezer-mt.js` 管理待翻译的显示文本、会话内缓存和语言切换。`mt/freezer-mt-worker.js` 在浏览器 Worker 中用 WebAssembly 运行模型。模型和运行时由应用提供，从当前页面的同源地址加载，第一次遇到可翻译的中文才初始化。部署无需另行配置，待翻译的文字只在设备上处理。引擎不可用时，界面保留原文。

## 随包依赖

- Transformers.js `3.8.1`，Apache-2.0。许可证位于 `mt/vendor/TRANSFORMERS-LICENSE.txt`。[上游仓库](https://github.com/huggingface/transformers.js)
- ONNX Runtime Web `1.22.0-dev.20250409-89f8206ba4`，MIT。许可证和第三方声明位于 `mt/vendor/`。[上游仓库](https://github.com/microsoft/onnxruntime)
- Helsinki-NLP 的 `opus-mt-zh-en` 中英模型，原作者为 University of Helsinki Language Technology Research Group，采用 CC BY 4.0。包内使用 Xenova 转换并量化的 ONNX 权重，来源修订为 `39d480d52a9ea3065a1f117adfe4dbc55de10e6f`。[原模型](https://huggingface.co/Helsinki-NLP/opus-mt-zh-en) · [ONNX 转换版](https://huggingface.co/Xenova/opus-mt-zh-en/tree/39d480d52a9ea3065a1f117adfe4dbc55de10e6f) · [许可证](https://creativecommons.org/licenses/by/4.0/)
