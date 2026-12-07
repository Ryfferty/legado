import assert from 'node:assert/strict'
import test from 'node:test'
import {
  REVIEW_ALLOWED_ATTR,
  REVIEW_ALLOWED_TAGS,
  REVIEW_ATTR_CHECK,
  REVIEW_FORMAT_HTML,
  REVIEW_SUBTREE_REMOVED_TAGS,
  isReviewAttributeAllowed,
  isSafeReviewHref,
  sanitizeReviewRichText,
} from '../src/utils/reviewRichText.js'

// 双端同一张白名单表：本清单与 Android 端
// app/src/test/java/io/legado/app/model/analyzeRule/ReviewRichTextTest.kt 的
// `whitelist is closed to exactly fifteen tags with anchor href only` 用同一组期望值。
test('whitelist matches the frozen fifteen-tag table shared with Android', () => {
  assert.deepEqual(REVIEW_ALLOWED_TAGS, [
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
  ])
  assert.deepEqual(REVIEW_ALLOWED_ATTR, ['href'])
  // 属性策略是标签—属性二元组，不是全局 href 放行
  assert.equal(isReviewAttributeAllowed('href', 'a'), true)
  assert.equal(isReviewAttributeAllowed('href', 'A'), true)
  assert.equal(isReviewAttributeAllowed('HREF', 'a'), true)
  assert.equal(isReviewAttributeAllowed('href', 'b'), false)
  assert.equal(isReviewAttributeAllowed('href', 'strong'), false)
  assert.equal(isReviewAttributeAllowed('aria-label', 'a'), false)
  assert.equal(isReviewAttributeAllowed('target', 'a'), false)
  assert.equal(isReviewAttributeAllowed(null, 'a'), false)
  assert.equal(isReviewAttributeAllowed('href', null), false)
  assert.equal(REVIEW_ATTR_CHECK, isReviewAttributeAllowed)
  assert.deepEqual(REVIEW_SUBTREE_REMOVED_TAGS, [
    'script',
    'style',
    'iframe',
    'object',
    'embed',
  ])
  assert.equal(REVIEW_FORMAT_HTML, 'html')
})

test('only http and https hrefs are safe (case insensitive, decoded values)', () => {
  for (const href of ['http://x', 'https://x', 'HTTP://X/Y', 'HTTPS://x?y=1#z']) {
    assert.equal(isSafeReviewHref(href), true, href)
  }
  for (const href of [
    'javascript:alert(1)',
    'JaVaScRiPt:alert(1)',
    'data:text/html;base64,PHNjcmlwdD4=',
    'vbscript:x',
    '/relative',
    '#anchor',
    'ftp://x',
    'httpx://x',
    ' javascript:x',
    'java\tscript:x',
    '',
  ]) {
    assert.equal(isSafeReviewHref(href), false, href)
  }
  assert.equal(isSafeReviewHref(null), false)
  assert.equal(isSafeReviewHref(undefined), false)
  assert.equal(isSafeReviewHref(123), false)
})

// 真实 DOMPurify 行为（15 标签/子树删除/实体解码后的 href 判定）需浏览器 DOM，
// 按批五安排在波二用真 DOM 环境验证；本用例验证本模块注入 DOMPurify 的
// 配置闭包与渲染后处理（href 降级、target/rel 强制）逻辑本身。
test('sanitizeReviewRichText passes the closed config and hardens anchors', () => {
  const makeAnchor = initialHref => ({
    attrs: initialHref === null ? {} : { href: initialHref },
    getAttribute(name) {
      return name === 'href' ? (this.attrs.href ?? null) : null
    },
    removeAttribute(name) {
      delete this.attrs[name]
    },
    setAttribute(name, value) {
      this.attrs[name] = value
    },
  })

  const safe = makeAnchor('https://example.com/x')
  const unsafe = makeAnchor('javascript:alert(1)')
  const relative = makeAnchor('/relative')
  const bare = makeAnchor(null)
  const body = {
    anchors: [safe, unsafe, relative, bare],
    querySelectorAll(selector) {
      if (selector === 'a') return this.anchors
      if (selector === 'pre') return []
      throw new Error('unexpected selector ' + selector)
    },
    innerHTML: '<b>sanitized</b>',
  }

  let capturedHtml = null
  let capturedConfig = null
  const purify = {
    sanitize(html, config) {
      capturedHtml = html
      capturedConfig = config
      return body
    },
  }

  const result = sanitizeReviewRichText('<b>input</b>', purify)

  assert.equal(capturedHtml, '<b>input</b>')
  assert.equal(result, '<b>sanitized</b>')
  // 二道净化配置与冻结白名单同表；全局属性为空，href 仅按 a[href] 二元组放行
  assert.equal(capturedConfig.ALLOWED_TAGS, REVIEW_ALLOWED_TAGS)
  assert.deepEqual(capturedConfig.ALLOWED_ATTR, [])
  assert.equal(capturedConfig.ADD_ATTR, REVIEW_ATTR_CHECK)
  assert.equal(capturedConfig.FORBID_CONTENTS, REVIEW_SUBTREE_REMOVED_TAGS)
  assert.equal(capturedConfig.ALLOW_DATA_ATTR, false)
  assert.equal(capturedConfig.ALLOW_ARIA_ATTR, false)
  assert.equal(capturedConfig.KEEP_CONTENT, true)
  assert.equal(capturedConfig.RETURN_DOM, true)
  // 安全链接保留 href 并强制 target=_blank rel=noopener noreferrer
  assert.deepEqual(safe.attrs, {
    href: 'https://example.com/x',
    target: '_blank',
    rel: 'noopener noreferrer',
  })
  // 不安全/相对 href 去属性保文本（a 退化为纯文本）
  assert.deepEqual(unsafe.attrs, {})
  assert.deepEqual(relative.attrs, {})
  assert.deepEqual(bare.attrs, {})
})
