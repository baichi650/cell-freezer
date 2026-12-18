# Freezer i18n

独立的中英文适配模块。所有界面文案的唯一来源，与业务代码分离。

## 目录

```
deploy-package/i18n/
├── freezer-i18n.js          核心：查表、插值、语言状态、DOM 应用、审计
├── freezer-i18n-loader.js   加载器：读取 locales/*.json 并注册
├── locales/
│   ├── zh.json              中文（565 键）
│   └── en.json              英文（565 键，与中文完全对齐）
├── test-i18n.js             测试（node test-i18n.js）
└── README.md
```

## 引入方式

在页面 `<head>` 中，于业务脚本之前加载：

```html
<script src="i18n/freezer-i18n.js"></script>
<script src="i18n/freezer-i18n-loader.js"></script>
<script>
  FreezerI18NLoader.load().then(function (result) {
    if (result.failed.length) console.warn('i18n 缺失：', result.failed);
    FreezerI18N.applyToDom();
    // 之后业务代码直接调用 FreezerI18N.t(...)
  });
</script>
```

## API

| 方法 | 说明 |
|---|---|
| `t(key, vars)` | 取当前语言文案，`{name}` 占位符用 `vars` 替换 |
| `has(key)` | 键是否存在于任一语言包 |
| `setLang(lang)` | 切换语言（`zh` / `en`），写入 localStorage 并触发监听 |
| `getLang()` | 当前语言 |
| `init(preferred)` | 恢复已存选择 → 浏览器语言 → 中文 |
| `detectLang(preferred)` | 仅探测，不改变状态 |
| `onChange(fn)` | 订阅语言切换，返回取消函数 |
| `applyToDom(scope)` | 应用 `data-i18n*` 属性到 DOM |
| `audit()` | 双语缺口、英文残留中文的审计结果 |
| `register(lang, dict)` / `registerAll(map)` | 注册或增量合并语言包 |

## 声明式文案

```html
<button data-i18n="viewGrid">容器页面</button>
<input data-i18n-placeholder="sidebarSearch" placeholder="搜索...">
<button data-i18n-title="toolbarOpen" data-i18n-aria-label="toolbarOpen">…</button>
```

`applyToDom()` 会填充 `textContent` / `placeholder` / `title` / `aria-label`。
若某键缺失，**保留作者写的原文**，不会清空。

## 设计取舍

**为什么不用 i18next / i18n-node**

两者都需要 npm 依赖与打包步骤。本项目是无构建链的单文件 SPA（`freezer-mobile.html`
直接由 `xlsx.full.min.js` 同级加载），引入依赖会新增构建产物与版本管理负担。
本模块保持同样的核心能力（查表、插值、回退、语言持久化、DOM 应用、审计），
零依赖、ES5 语法，可直接 `<script src>` 引入，也能在 Node 中 `require` 做测试。

**未知键返回键名本身**

而不是空字符串。这样缺失翻译在界面上立即可见（显示 `noAccessMsg`），
配合 `test-i18n.js` 的「421 个 t() 键全部可解析」测试可在提交前拦住。

**占位符用 `{name}`**

与项目既有的 `t('inventoryTitle', { name, count })` 调用保持一致，无需改动调用点。

## 已修复的缺陷

模块建立过程中修复了原内联字典的三个真实问题：

1. **四个键挂错对象** — 原 `I18N` 字面量中有一处 `},` 提前闭合了 `zh` 包，
   导致 `privateFolder` / `privateBox` / `otherUser` / `noAccessMsg`
   被挂到 `I18N` 容器上而非 `zh` 包内。`t()` 查的是 `I18N[currentLang][key]`，
   所以这四个键在两种语言下都显示原始键名。现已归位。
2. **`virusP` 未定义** — `t('virusP')` 被判毒株代数时调用，但两个包都没有此键。
   现补为中文「代次 (P)」/ 英文「Passage (P)」。
3. **英文包缺少中文对应** — 那四个键的英文值原本也是中文（从未翻译）。
   现为 Private folder / Private box / another user / 完整英文句子。

## 测试

```bash
node deploy-package/i18n/test-i18n.js
```

覆盖：API 完整性、默认语言、双语注册、查表、未知键行为、插值、语言持久化、
不支持语言回退、浏览器语言探测、切换监听、双键对齐、英文无中文残留、
应用中全部 `t()` 键可解析、中英占位符一致、四个修复键与 `virusP`。

## 维护

改文案只动 `locales/*.json`，不碰 JS。新增语言：
1. 在 `locales/` 加 `<lang>.json`；
2. 在 `freezer-i18n.js` 的 `SUPPORTED` 数组和 `loader` 的 `LOCALES` 中加入该语言码。

`audit()` 可随时报告缺口：

```js
FreezerI18N.audit()
// { totalKeys, counts:{zh,en}, missing:{zh:[],en:[]}, untranslatedEnglish:[] }
```
