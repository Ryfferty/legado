/**
 * 段评富文本净化策略（v3.1 项20）。
 *
 * 与 Android 端 app/src/main/java/io/legado/app/model/analyzeRule/ReviewRichText.kt
 * 保持同一张白名单表：15 个标签、仅 a[href]、http/https 协议（大小写不敏感）。
 *
 * 服务端（解析层）已用 jsoup 净化并把规范化 HTML 放回 text；本模块在渲染前做
 * 防御性二道净化（DOMPurify 独立配置，不动 ChapterContent 的正文净化策略）。
 *
 * 本文件保持纯 ES 模块、零依赖，可被 node --test 直接导入；
 * DOMPurify 实例由浏览器侧调用方（ReviewRichText.vue）注入。
 *
 * 评论长内容三预算（批九 P6-04 / 方案 §2A-4，双端同源常量表）：
 * - 输入硬限：原始输入 16384 UTF-8 字节，unwrapTemplates／DOMPurify 前在 UTF-8
 *   序列边界安全截断；
 * - 显示预算：净化后内容树文本 4096 Unicode code point（初始软截断 1024、
 *   展开显示至 4096，均按 code point 计、不拆 UTF-16 代理对）；
 * - 树限：净化后内容树 4096 节点（元素＋文本节点）／深度 32（内容树首元素深度 1，
 *   子节点深度＋1；wrapper 根（DOMPurify 净化片段根）不计节点不计深度）。
 * 统计对象是净化后内容树（purify.sanitize RETURN_DOM:true 返回的净化片段，
 * innerHTML 序列化前）；超限降级为同一棵计数树的纯文本（HTML 转义）并标记
 * truncated，不执行富文本渲染。
 */

export const REVIEW_FORMAT_HTML = 'html'

/** 输入硬限：原始输入最大 UTF-8 字节数（解析前按字节计，序列边界截断）。 */
export const INPUT_MAX_UTF8_BYTES = 16384

/** 显示预算：净化后输出最大 Unicode code point 数。 */
export const DISPLAY_MAX_CODE_POINTS = 4096

/** 显示预算：初始软截断 code point 数。 */
export const DISPLAY_SOFT_TRUNCATE_CODE_POINTS = 1024

/** 树限：净化后内容树最大节点数（元素＋文本节点，wrapper 不计）。 */
export const TREE_MAX_NODES = 4096

/** 树限：净化后内容树最大深度（内容树首元素深度 1；wrapper 不计深度）。 */
export const TREE_MAX_DEPTH = 32

/** 展开/收起/截断标记文案（与 Android ReviewRichText 同名常量同值）。 */
export const LABEL_EXPAND = '展开'
export const LABEL_COLLAPSE = '收起'
export const ELLIPSIS = '…'
export const TRUNCATED_MARKER = '（已截断）'

/** 允许标签（闭合集合，双端同表）。 */
export const REVIEW_ALLOWED_TAGS = [
  'a',
  'b',
  'strong',
  'i',
  'em',
  'u',
  's',
  'br',
  'p',
  'blockquote',
  'pre',
  'code',
  'ul',
  'ol',
  'li',
]

/**
 * 允许属性：仅 a[href]（语义表；不直接作为 DOMPurify 的全局 ALLOWED_ATTR）。
 * DOMPurify 的 ALLOWED_ATTR 是按属性名全局放行的，直接传 ['href'] 会让任何
 * 允许标签上的 href 都通过；真正的标签—属性二元组限制由
 * REVIEW_ATTR_CHECK 经 ADD_ATTR 谓词实施（锁定版 dompurify 3.4.15 支持
 * ADD_ATTR: (attributeName, tagName) => boolean）。
 */
export const REVIEW_ALLOWED_ATTR = ['href']

/** 标签—属性二元组检查：只允许 a[href]。 */
export const isReviewAttributeAllowed = (attributeName, tagName) => {
  if (typeof attributeName !== 'string' || typeof tagName !== 'string') return false
  return tagName.toLowerCase() === 'a' && attributeName.toLowerCase() === 'href'
}

export const REVIEW_ATTR_CHECK = isReviewAttributeAllowed

/** 连子树整体删除的标签（内容视作代码，不保留）；其余白名单外标签去标签保留子文本。 */
export const REVIEW_SUBTREE_REMOVED_TAGS = ['script', 'style', 'iframe', 'object', 'embed']

const SAFE_HREF_PATTERN = /^https?:\/\//i
const TEMPLATE_TAG_PATTERN = /<template[\s>/]/i

/**
 * HTML 解析器会丢弃 `<pre>` 起始标签后紧跟的一个换行。任何 DOM→字符串的中间结果
 * 若把 pre 内容的首个换行直接放在标签后，下一次解析/净化会继续丢行，破坏幂等与
 * 内容空白。与 Android ReviewRichText 相同：首个文本子节点以换行开始时补一个
 * 保护换行。中间串与最终输出都必须先经过本函数，否则后面的解析又把换行吃掉。
 */
const stabilizePreLeadingNewline = root => {
  for (const pre of root.querySelectorAll('pre')) {
    const first = pre.firstChild
    if (first && first.nodeType === 3 && first.data.startsWith('\n')) {
      first.data = '\n' + first.data
    }
  }
}

/**
 * 顶层/嵌套 <template> 的文本按其 content DocumentFragment 存放，DOMPurify 删除
 * 未允许元素时只 hoist element.childNodes，不会搬运 template.content，因此会连
 * 文本一起丢。契约要求“仅五类删子树，其余 unwrap 保文”，这里先在不执行脚本的
 * 惰性文档里把 template 展开为其 content 子节点，再交给 DOMPurify 做安全净化。
 * 仅在输入确实含 template 时启用；非浏览器环境（无 DOMParser）跳过，由 DOMPurify
 * 自身策略处理。
 *
 * 序列化中间串前必须先稳定 pre 首换行：DOMParser 解析已按 HTML 规则消费了 pre 的
 * 一个起始换行，若此处直接 innerHTML，DOMPurify 再解析时会再消费一个，最终保护
 * 已无法恢复（template 与 pre 同片段、template 内 pre、注释中伪命中 <template>
 * 均会触发）。补一个保护换行后，中间串与无 template 路径的规范串同形。
 */
const unwrapTemplates = html => {
  if (typeof html !== 'string' || !TEMPLATE_TAG_PATTERN.test(html)) return html
  if (typeof DOMParser === 'undefined') return html
  const doc = new DOMParser().parseFromString('<body>' + html, 'text/html')
  let guard = 0
  while (doc.body.querySelector('template') && guard++ < 100) {
    const template = doc.body.querySelector('template')
    const fragment = doc.createDocumentFragment()
    while (template.content.firstChild) {
      fragment.appendChild(template.content.firstChild)
    }
    template.replaceWith(fragment)
  }
  stabilizePreLeadingNewline(doc.body)
  return doc.body.innerHTML
}

/**
 * a[href] 安全校验：仅 http/https（大小写不敏感）。
 * 输入为实体解码后的属性值（浏览器 DOM attribute 已由解析器解码）；
 * javascript:/data:/相对链接等一律拒绝，由调用方去掉 href 属性保留文本。
 */
export const isSafeReviewHref = href => {
  if (typeof href !== 'string') return false
  return SAFE_HREF_PATTERN.test(href)
}

// ---------- 输入硬限（UTF-8 字节，序列边界安全截断） ----------

/** 返回 [index] 处一个字符（含代理对）占用的 UTF-16 单元数与 UTF-8 字节数。 */
const utf8SequenceAt = (input, index) => {
  const unit = input.charCodeAt(index)
  if (unit >= 0xd800 && unit <= 0xdbff) {
    const next = index + 1 < input.length ? input.charCodeAt(index + 1) : -1
    if (next >= 0xdc00 && next <= 0xdfff) {
      return { units: 2, bytes: 4 }
    }
    // 孤立高代理：与 Java/Kotlin UTF-8 编码器一致按 1 字节替换字符计
    return { units: 1, bytes: 1 }
  }
  if (unit >= 0xdc00 && unit <= 0xdfff) {
    return { units: 1, bytes: 1 }
  }
  if (unit <= 0x7f) return { units: 1, bytes: 1 }
  if (unit <= 0x7ff) return { units: 1, bytes: 2 }
  return { units: 1, bytes: 3 }
}

/**
 * 输入硬限：原始输入 UTF-8 字节数超过 maxBytes 时在 UTF-8 序列边界安全截断
 * （不切断多字节序列，也不拆 UTF-16 代理对）。与 Android limitInputUtf8Bytes 同算法。
 */
export const limitInputUtf8Bytes = (input, maxBytes = INPUT_MAX_UTF8_BYTES) => {
  if (typeof input !== 'string') return { text: '', truncated: false, utf8Bytes: 0 }
  if (maxBytes <= 0) {
    return { text: '', truncated: input.length > 0, utf8Bytes: 0 }
  }
  let bytes = 0
  let index = 0
  while (index < input.length) {
    const seq = utf8SequenceAt(input, index)
    if (bytes + seq.bytes > maxBytes) {
      return { text: input.slice(0, index), truncated: true, utf8Bytes: bytes }
    }
    bytes += seq.bytes
    index += seq.units
  }
  return { text: input, truncated: false, utf8Bytes: bytes }
}

// ---------- Unicode code point 计数/截断（不拆代理对） ----------

/** Unicode code point 计数：UTF-16 代理对按 1 个 code point 计，不拆分。 */
export const countCodePoints = text => {
  if (typeof text !== 'string') return 0
  let count = 0
  for (let i = 0; i < text.length; i++) {
    const unit = text.charCodeAt(i)
    if (unit >= 0xd800 && unit <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1)
      if (next >= 0xdc00 && next <= 0xdfff) i++
    }
    count++
  }
  return count
}

/** 按 Unicode code point 前缀截断：绝不拆开 UTF-16 代理对。 */
export const truncateCodePoints = (text, maxCodePoints) => {
  if (typeof text !== 'string' || maxCodePoints <= 0) return ''
  let count = 0
  let i = 0
  while (i < text.length && count < maxCodePoints) {
    const unit = text.charCodeAt(i)
    if (unit >= 0xd800 && unit <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1)
      if (next >= 0xdc00 && next <= 0xdfff) i++
    }
    i++
    count++
  }
  return i >= text.length ? text : text.slice(0, i)
}

// ---------- 净化后内容树：有界计数、文本收集、按 code point 截断 ----------

const childNodesArray = node => {
  if (!node || !node.childNodes) return []
  const kids = node.childNodes
  const result = []
  for (let i = 0; i < kids.length; i++) result.push(kids[i])
  return result
}

/**
 * 有界遍历净化后内容树计节点/深度：
 * - wrapper 根（DOMPurify 净化片段根）不计节点、不计深度；
 * - 节点＝元素节点＋文本节点；
 * - 内容树首元素深度 1，子节点（元素或文本）深度＋1；
 * - 一旦超过树限立即停止（有界遍历），返回已观测到的超额计数。
 */
export const measureTree = root => {
  let nodeCount = 0
  let maxDepth = 0
  const stack = []
  const roots = childNodesArray(root)
  for (let i = roots.length - 1; i >= 0; i--) {
    stack.push({ node: roots[i], depth: 1 })
  }
  while (stack.length > 0) {
    const frame = stack.pop()
    const node = frame.node
    const depth = frame.depth
    if (!node) continue
    if (node.nodeType === 3) {
      nodeCount++
      if (depth > maxDepth) maxDepth = depth
    } else if (node.nodeType === 1) {
      nodeCount++
      if (depth > maxDepth) maxDepth = depth
      const kids = childNodesArray(node)
      for (let i = kids.length - 1; i >= 0; i--) {
        stack.push({ node: kids[i], depth: depth + 1 })
      }
    } else {
      continue
    }
    if (nodeCount > TREE_MAX_NODES || maxDepth > TREE_MAX_DEPTH) {
      return { nodeCount, depth: maxDepth, withinLimits: false }
    }
  }
  return { nodeCount, depth: maxDepth, withinLimits: true }
}

/** 迭代按文档顺序拼接内容树文本节点数据（wrapper 不计，不递归以防深树栈溢出）。 */
export const collectTreeText = root => {
  let out = ''
  const stack = []
  const roots = childNodesArray(root)
  for (let i = roots.length - 1; i >= 0; i--) {
    stack.push(roots[i])
  }
  while (stack.length > 0) {
    const node = stack.pop()
    if (!node) continue
    if (node.nodeType === 3) {
      out += node.data ?? ''
    } else if (node.nodeType === 1) {
      const kids = childNodesArray(node)
      for (let i = kids.length - 1; i >= 0; i--) {
        stack.push(kids[i])
      }
    }
  }
  return out
}

const flattenContentNodes = root => {
  const list = []
  const stack = []
  const roots = childNodesArray(root)
  for (let i = roots.length - 1; i >= 0; i--) {
    stack.push(roots[i])
  }
  while (stack.length > 0) {
    const node = stack.pop()
    if (!node) continue
    list.push(node)
    if (node.nodeType === 1) {
      const kids = childNodesArray(node)
      for (let i = kids.length - 1; i >= 0; i--) {
        stack.push(kids[i])
      }
    }
  }
  return list
}

const removeNode = node => {
  if (!node) return
  if (node.parentNode && typeof node.parentNode.removeChild === 'function') {
    node.parentNode.removeChild(node)
    return
  }
  if (typeof node.remove === 'function') node.remove()
}

/**
 * 在净化后内容树上按文本 code point 截断：保留前 maxCodePoints 个 code point
 * （仅在文本节点边界或 code point 边界切分，不拆代理对），删除其后的全部节点，
 * 保持剩余树为合法 HTML 树。mutate root 的内容树。
 */
export const truncateTreeText = (root, maxCodePoints) => {
  const flat = flattenContentNodes(root)
  let total = 0
  for (const node of flat) {
    if (node.nodeType === 3) total += countCodePoints(node.data ?? '')
  }
  if (total <= maxCodePoints) {
    return { totalCodePoints: total, keptCodePoints: total, truncated: false }
  }
  const cap = Math.max(0, maxCodePoints)
  let remaining = cap
  let keepIndex = -1
  let cutPrefix = null
  let removeFrom = flat.length
  for (let i = 0; i < flat.length; i++) {
    const node = flat[i]
    if (node.nodeType !== 3) continue
    const data = node.data ?? ''
    const len = countCodePoints(data)
    if (remaining <= 0) {
      removeFrom = i
      break
    }
    if (len <= remaining) {
      remaining -= len
      keepIndex = i
      if (remaining === 0) {
        removeFrom = i + 1
        break
      }
    } else {
      cutPrefix = truncateCodePoints(data, remaining)
      keepIndex = i
      removeFrom = i
      remaining = 0
      break
    }
  }
  if (cutPrefix !== null) {
    const cutNode = flat[keepIndex]
    if (cutPrefix.length === 0) {
      removeFrom = keepIndex
    } else {
      cutNode.data = cutPrefix
      removeFrom = keepIndex + 1
    }
  }
  for (let i = flat.length - 1; i >= removeFrom; i--) {
    removeNode(flat[i])
  }
  return { totalCodePoints: total, keptCodePoints: cap, truncated: true }
}

/** 把净化后纯文本转义为可安全作为 HTML 文本渲染的串（& < > 转义，Unicode 原样）。 */
export const escapeHtmlText = text => {
  if (typeof text !== 'string') return ''
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

// ---------- 净化后 HTML 的显示预算（字符串级，纯函数可 Node 测试） ----------

const NAMED_ENTITIES = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
  nbsp: '\u00a0',
}

const decodeHtmlEntities = text => {
  if (!text.includes('&')) return text
  return text.replace(/&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);/g, (match, body) => {
    if (body[0] === '#') {
      const hex = body[1] === 'x' || body[1] === 'X'
      const code = Number.parseInt(hex ? body.slice(2) : body.slice(1), hex ? 16 : 10)
      if (Number.isFinite(code) && code >= 0 && code <= 0x10ffff) {
        try {
          return String.fromCodePoint(code)
        } catch {
          return match
        }
      }
      return match
    }
    const named = NAMED_ENTITIES[body.toLowerCase()]
    return named === undefined ? match : named
  })
}

const REVIEW_VOID_TAGS = new Set(['br'])

const tokenizeReviewHtml = html => {
  const tokens = []
  let i = 0
  while (i < html.length) {
    const lt = html.indexOf('<', i)
    if (lt === -1) {
      tokens.push({ type: 'text', value: html.slice(i) })
      break
    }
    if (lt > i) tokens.push({ type: 'text', value: html.slice(i, lt) })
    let j = lt + 1
    let quote = null
    while (j < html.length) {
      const ch = html[j]
      if (quote) {
        if (ch === quote) quote = null
      } else if (ch === '"' || ch === "'") {
        quote = ch
      } else if (ch === '>') {
        break
      }
      j++
    }
    if (j >= html.length) {
      tokens.push({ type: 'text', value: html.slice(lt) })
      break
    }
    const raw = html.slice(lt, j + 1)
    if (raw.startsWith('</')) {
      tokens.push({ type: 'close', name: raw.slice(2, -1).trim().toLowerCase() })
    } else {
      const match = /^<\s*([a-zA-Z][a-zA-Z0-9]*)/.exec(raw)
      const name = match ? match[1].toLowerCase() : ''
      if (!name) {
        tokens.push({ type: 'text', value: raw })
      } else {
        const selfClosing = raw.endsWith('/>') || REVIEW_VOID_TAGS.has(name)
        tokens.push({ type: 'open', name, raw, selfClosing })
      }
    }
    i = j + 1
  }
  return tokens
}

const countReviewHtmlTextCodePoints = html => {
  if (typeof html !== 'string' || html.length === 0) return 0
  let total = 0
  for (const token of tokenizeReviewHtml(html)) {
    if (token.type === 'text') total += countCodePoints(decodeHtmlEntities(token.value))
  }
  return total
}

/**
 * 在净化后 HTML 串上按显示文本 code point 截断：保留前 maxCodePoints 个可见文本
 * code point（不拆代理对/不切实体），丢弃其后的内容并补齐闭合标签，产出合法 HTML。
 */
export const truncateReviewHtmlText = (html, maxCodePoints) => {
  if (typeof html !== 'string') {
    return { html: '', totalCodePoints: 0, keptCodePoints: 0, truncated: false }
  }
  const tokens = tokenizeReviewHtml(html)
  let total = 0
  for (const token of tokens) {
    if (token.type === 'text') total += countCodePoints(decodeHtmlEntities(token.value))
  }
  if (total <= maxCodePoints) {
    return { html, totalCodePoints: total, keptCodePoints: total, truncated: false }
  }
  const cap = Math.max(0, maxCodePoints)
  let remaining = cap
  let out = ''
  const openStack = []
  let done = false
  for (const token of tokens) {
    if (done) break
    if (token.type === 'text') {
      const decoded = decodeHtmlEntities(token.value)
      const len = countCodePoints(decoded)
      if (len <= remaining) {
        out += escapeHtmlText(decoded)
        remaining -= len
        if (remaining === 0) done = true
      } else {
        out += escapeHtmlText(truncateCodePoints(decoded, remaining))
        remaining = 0
        done = true
      }
    } else if (token.type === 'open') {
      out += token.raw
      if (!token.selfClosing) openStack.push(token.name)
    } else if (token.type === 'close') {
      out += token.raw
      const idx = openStack.lastIndexOf(token.name)
      if (idx >= 0) openStack.length = idx
    }
  }
  while (openStack.length > 0) {
    out += `</${openStack.pop()}>`
  }
  return { html: out, totalCodePoints: total, keptCodePoints: cap, truncated: true }
}

/** 显示层预算（纯文本）：超软限 1024 收起、可展开至 4096，超 4096 标记 hardTruncated。 */
export const displayText = (text, expanded = false) => {
  const source = typeof text === 'string' ? text : ''
  const total = countCodePoints(source)
  const limit = expanded ? DISPLAY_MAX_CODE_POINTS : DISPLAY_SOFT_TRUNCATE_CODE_POINTS
  const truncated = total > limit
  const expandable = total > DISPLAY_SOFT_TRUNCATE_CODE_POINTS
  const hardTruncated = total > DISPLAY_MAX_CODE_POINTS
  const shown = truncated ? truncateCodePoints(source, limit) : source
  return {
    text: shown,
    totalCodePoints: total,
    truncated,
    expandable,
    hardTruncated,
    expanded,
  }
}

/** 显示层预算（富文本）：在已净化 HTML 上按可见文本 code point 软截断 1024 / 上限 4096。 */
export const displayHtml = (sanitizedHtml, expanded = false) => {
  const source = typeof sanitizedHtml === 'string' ? sanitizedHtml : ''
  const total = countReviewHtmlTextCodePoints(source)
  const limit = expanded ? DISPLAY_MAX_CODE_POINTS : DISPLAY_SOFT_TRUNCATE_CODE_POINTS
  const truncated = total > limit
  const expandable = total > DISPLAY_SOFT_TRUNCATE_CODE_POINTS
  const hardTruncated = total > DISPLAY_MAX_CODE_POINTS
  const html = truncated ? truncateReviewHtmlText(source, limit).html : source
  return {
    html,
    totalCodePoints: total,
    truncated,
    expandable,
    hardTruncated,
    expanded,
  }
}

/**
 * 渲染前防御性二道净化＋三预算：输入硬限（unwrapTemplates／DOMPurify 前截断）→
 * DOMPurify RETURN_DOM 净化片段上计节点/深度（wrapper 片段根不计；超限取同一棵
 * 计数树的纯文本并转义）→ 显示预算（文本 4096 code point）。超限一律不崩溃。
 */
export const sanitizeReviewRichTextWithBudget = (html, purify) => {
  const input = limitInputUtf8Bytes(typeof html === 'string' ? html : '')
  const source = unwrapTemplates(input.text)
  const body = purify.sanitize(source, {
    ALLOWED_TAGS: REVIEW_ALLOWED_TAGS,
    // 评论片段按 body 片段上下文解析（与 Android Jsoup.parseBodyFragment 对齐）：
    // 否则顶层 template/title 会被浏览器解析器放进 head，只取 body 时会丢文本。
    FORCE_BODY: true,
    // 全局属性为空：href 不能作为全局 ALLOWED_ATTR（那会对所有允许标签放行）
    ALLOWED_ATTR: [],
    // 按标签限制属性：仅 a[href]
    ADD_ATTR: REVIEW_ATTR_CHECK,
    FORBID_CONTENTS: REVIEW_SUBTREE_REMOVED_TAGS,
    // DOMPurify 默认放行 data-*/aria-*；契约要求全局属性为空，必须显式关闭
    ALLOW_DATA_ATTR: false,
    ALLOW_ARIA_ATTR: false,
    KEEP_CONTENT: true,
    RETURN_DOM: true,
  })
  for (const anchor of body.querySelectorAll('a')) {
    const href = anchor.getAttribute('href')
    if (href === null || !isSafeReviewHref(href)) {
      anchor.removeAttribute('href')
      continue
    }
    anchor.setAttribute('target', '_blank')
    anchor.setAttribute('rel', 'noopener noreferrer')
  }
  stabilizePreLeadingNewline(body)
  // 统计阶段冻结：DOMPurify RETURN_DOM 净化片段（innerHTML 序列化前），wrapper 根不计。
  const measurement = measureTree(body)
  const treeText = collectTreeText(body)
  const totalTextCodePoints = countCodePoints(treeText)
  if (!measurement.withinLimits) {
    // 降级来源＝计数的同一棵净化树，不是未净化原文、也不是另一棵中间结果。
    const plain = truncateCodePoints(treeText, DISPLAY_MAX_CODE_POINTS)
    const kept = countCodePoints(plain)
    const textTruncated = totalTextCodePoints > DISPLAY_MAX_CODE_POINTS
    return {
      html: escapeHtmlText(plain),
      truncated: true,
      inputTruncated: input.truncated,
      degraded: true,
      textTruncated,
      nodeCount: measurement.nodeCount,
      depth: measurement.depth,
      textCodePoints: kept,
    }
  }
  const textTruncated = totalTextCodePoints > DISPLAY_MAX_CODE_POINTS
  if (textTruncated) {
    truncateTreeText(body, DISPLAY_MAX_CODE_POINTS)
  }
  const kept = textTruncated ? DISPLAY_MAX_CODE_POINTS : totalTextCodePoints
  return {
    html: body.innerHTML,
    truncated: input.truncated || textTruncated,
    inputTruncated: input.truncated,
    degraded: false,
    textTruncated,
    nodeCount: measurement.nodeCount,
    depth: measurement.depth,
    textCodePoints: kept,
  }
}

/**
 * 渲染前防御性二道净化：只接收服务端已净化的 HTML，输出可直接给 v-html 的串。
 * purify 传入浏览器环境的 DOMPurify 实例（本模块不 import dompurify，
 * 以保持 node --test 可直接导入纯策略部分）。
 * 保留链接强制 target=_blank、rel=noopener noreferrer；不安全 href 去属性保文本。
 * 长内容三预算见 sanitizeReviewRichTextWithBudget；本函数保留原返回串签名。
 */
export const sanitizeReviewRichText = (html, purify) =>
  sanitizeReviewRichTextWithBudget(html, purify).html

/** 渲染计划：净化＋三预算合并结果（与 Android ReviewRichText.planRender 同字段）。 */
export const planRender = (html, purify, expanded = false) => {
  const sanitized = sanitizeReviewRichTextWithBudget(html, purify)
  const display = displayHtml(sanitized.html, expanded)
  return {
    html: display.html,
    totalCodePoints: display.totalCodePoints,
    truncated: sanitized.truncated || display.truncated,
    inputTruncated: sanitized.inputTruncated,
    degraded: sanitized.degraded,
    textTruncated: sanitized.textTruncated,
    softTruncated: display.truncated,
    hardTruncated: display.hardTruncated || sanitized.textTruncated,
    expandable: display.expandable,
    expanded,
    nodeCount: sanitized.nodeCount,
    depth: sanitized.depth,
  }
}
