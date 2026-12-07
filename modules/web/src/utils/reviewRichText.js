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
 */

export const REVIEW_FORMAT_HTML = 'html'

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

/**
 * 渲染前防御性二道净化：只接收服务端已净化的 HTML，输出可直接 v-html 的串。
 * purify 传入浏览器环境的 DOMPurify 实例（本模块不 import dompurify，
 * 以保持 node --test 可直接导入纯策略部分）。
 * 保留链接强制 target=_blank、rel=noopener noreferrer；不安全 href 去属性保文本。
 */
export const sanitizeReviewRichText = (html, purify) => {
  const source = unwrapTemplates(html)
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
  return body.innerHTML
}
