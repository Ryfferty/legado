export declare const REVIEW_FORMAT_HTML: 'html'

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

export declare const sanitizeReviewRichText: (html: string, purify: ReviewPurify) => string
