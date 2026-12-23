export declare const REVIEW_FORMAT_HTML: 'html'

/** 输入硬限：原始输入最大 UTF-8 字节数（与 Android ReviewRichText 同值）。 */
export declare const INPUT_MAX_UTF8_BYTES: 16384

/** 显示预算：净化后输出最大 Unicode code point 数。 */
export declare const DISPLAY_MAX_CODE_POINTS: 4096

/** 显示预算：初始软截断 code point 数。 */
export declare const DISPLAY_SOFT_TRUNCATE_CODE_POINTS: 1024

/** 树限：净化后内容树最大节点数（元素＋文本节点，wrapper 不计）。 */
export declare const TREE_MAX_NODES: 4096

/** 树限：净化后内容树最大深度（内容树首元素深度 1；wrapper 不计深度）。 */
export declare const TREE_MAX_DEPTH: 32

export declare const LABEL_EXPAND: string

export declare const LABEL_COLLAPSE: string

export declare const ELLIPSIS: string

export declare const TRUNCATED_MARKER: string

export declare const REVIEW_ALLOWED_TAGS: string[]

export declare const REVIEW_ALLOWED_ATTR: string[]

export declare const isReviewAttributeAllowed: (
  attributeName: unknown,
  tagName: unknown,
) => boolean

export declare const REVIEW_ATTR_CHECK: (
  attributeName: unknown,
  tagName: unknown,
) => boolean

export declare const REVIEW_SUBTREE_REMOVED_TAGS: string[]

export declare const isSafeReviewHref: (href: unknown) => boolean

/**
 * DOMPurify 实例的最小结构契约（浏览器侧注入；运行时由 DOMPurify 满足）。
 * sanitize(html, { RETURN_DOM: true }) 返回包含白名单内容的 body 元素。
 */
export declare type ReviewPurify = {
  sanitize: (html: string, config?: Record<string, unknown>) => unknown
}

export declare type ReviewInputLimitResult = {
  text: string
  truncated: boolean
  utf8Bytes: number
}

export declare type ReviewSanitizeResult = {
  html: string
  truncated: boolean
  inputTruncated: boolean
  degraded: boolean
  textTruncated: boolean
  nodeCount: number
  depth: number
  textCodePoints: number
}

export declare type ReviewTreeMeasurement = {
  nodeCount: number
  depth: number
  withinLimits: boolean
}

export declare type ReviewTextTruncateResult = {
  totalCodePoints: number
  keptCodePoints: number
  truncated: boolean
}

export declare type ReviewDisplayTextResult = {
  text: string
  totalCodePoints: number
  truncated: boolean
  expandable: boolean
  hardTruncated: boolean
  expanded: boolean
}

export declare type ReviewDisplayHtmlResult = {
  html: string
  totalCodePoints: number
  truncated: boolean
  expandable: boolean
  hardTruncated: boolean
  expanded: boolean
}

export declare type ReviewDisplayHtmlTruncateResult = {
  html: string
  totalCodePoints: number
  keptCodePoints: number
  truncated: boolean
}

export declare type ReviewRenderPlan = {
  html: string
  totalCodePoints: number
  truncated: boolean
  inputTruncated: boolean
  degraded: boolean
  textTruncated: boolean
  softTruncated: boolean
  hardTruncated: boolean
  expandable: boolean
  expanded: boolean
  nodeCount: number
  depth: number
}

/** 组件显示态：html 与 text 二选一（富文本模板用 html，纯文本模板用 text）。 */
export declare type ReviewDisplayState = {
  html: string
  text: string
  totalCodePoints: number
  truncated: boolean
  expandable: boolean
  hardTruncated: boolean
  expanded: boolean
}

export declare const limitInputUtf8Bytes: (
  input: string,
  maxBytes?: number,
) => ReviewInputLimitResult

export declare const countCodePoints: (text: string) => number

export declare const truncateCodePoints: (text: string, maxCodePoints: number) => string

export declare const measureTree: (root: unknown) => ReviewTreeMeasurement

export declare const collectTreeText: (root: unknown) => string

export declare const truncateTreeText: (root: unknown, maxCodePoints: number) => ReviewTextTruncateResult

export declare const escapeHtmlText: (text: string) => string

export declare const truncateReviewHtmlText: (
  html: string,
  maxCodePoints: number,
) => ReviewDisplayHtmlTruncateResult

export declare const displayText: (text: string, expanded?: boolean) => ReviewDisplayTextResult

export declare const displayHtml: (
  sanitizedHtml: string,
  expanded?: boolean,
) => ReviewDisplayHtmlResult

export declare const sanitizeReviewRichTextWithBudget: (
  html: string,
  purify: ReviewPurify,
) => ReviewSanitizeResult

export declare const sanitizeReviewRichText: (html: string, purify: ReviewPurify) => string

export declare const planRender: (
  html: string,
  purify: ReviewPurify,
  expanded?: boolean,
) => ReviewRenderPlan
