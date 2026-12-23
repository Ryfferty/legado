<template>
  <!--
    纯文本分支：Vue 转义插值，含 < 与 &lt; 一律字面显示（旧数据零改动）。
    富文本分支：content 为服务端解析层（jsoup）净化后的规范化 HTML，
    此处仅按同一张白名单做 DOMPurify 防御性二道净化后渲染。
    长内容三预算（方案 §2A-4）：净化输出初始软截断 1024 code point、可展开至 4096；
    超 4096 截断并显示 truncated 标记；展开/收起只切换已净化有界结果，不重解析原始串。
  -->
  <span v-if="isHtml" class="review-richtext review-richtext-html">
    <span class="review-richtext-content" v-html="display.html"></span>
    <span v-if="showEllipsis" class="review-richtext-ellipsis">{{ ELLIPSIS }}</span>
    <span v-if="showTruncatedMarker" class="review-richtext-truncated">{{ TRUNCATED_MARKER }}</span>
    <button
      v-if="display.expandable"
      type="button"
      class="review-richtext-toggle"
      @click="toggleExpanded"
    >
      {{ display.expanded ? LABEL_COLLAPSE : LABEL_EXPAND }}
    </button>
  </span>
  <span v-else class="review-richtext">
    <span class="review-richtext-content">{{ display.text }}</span>
    <span v-if="showEllipsis" class="review-richtext-ellipsis">{{ ELLIPSIS }}</span>
    <span v-if="showTruncatedMarker" class="review-richtext-truncated">{{ TRUNCATED_MARKER }}</span>
    <button
      v-if="display.expandable"
      type="button"
      class="review-richtext-toggle"
      @click="toggleExpanded"
    >
      {{ display.expanded ? LABEL_COLLAPSE : LABEL_EXPAND }}
    </button>
  </span>
</template>

<script setup lang="ts">
import DOMPurify from 'dompurify'
import { computed, ref } from 'vue'
import {
  ELLIPSIS,
  LABEL_COLLAPSE,
  LABEL_EXPAND,
  REVIEW_FORMAT_HTML,
  TRUNCATED_MARKER,
  displayHtml,
  displayText,
  sanitizeReviewRichTextWithBudget,
  type ReviewDisplayState,
  type ReviewPurify,
} from '@/utils/reviewRichText'

const props = defineProps<{
  content?: string | null
  contentFormat?: string | null
}>()

// format 声明判定与协议层一致：仅精确 "html"（区分大小写）
const isHtml = computed(
  () => props.contentFormat === REVIEW_FORMAT_HTML && !!props.content,
)

// DOMPurify 满足 ReviewPurify 的运行时结构；显式收窄类型，
// 避免与 dompurify 自带类型的重载签名耦合
const purify = DOMPurify as unknown as ReviewPurify

// 二道净化＋三预算只依赖内容与格式：展开/收起复用同一份已净化有界结果，不重解析原始串
const sanitized = computed(() => {
  if (!isHtml.value || !props.content) return null
  return sanitizeReviewRichTextWithBudget(props.content, purify)
})

const expanded = ref(false)

const toggleExpanded = () => {
  expanded.value = !expanded.value
}

const display = computed<ReviewDisplayState>(() => {
  const current = sanitized.value
  if (isHtml.value && current) {
    const rich = displayHtml(current.html, expanded.value)
    const hardTruncated = rich.hardTruncated || current.textTruncated
    return {
      html: rich.html,
      text: '',
      totalCodePoints: rich.totalCodePoints,
      truncated: rich.truncated || current.truncated,
      expandable: rich.expandable,
      hardTruncated,
      expanded: expanded.value,
    }
  }
  const plain = displayText(props.content ?? '', expanded.value)
  return {
    html: '',
    text: plain.text,
    totalCodePoints: plain.totalCodePoints,
    truncated: plain.truncated,
    expandable: plain.expandable,
    hardTruncated: plain.hardTruncated,
    expanded: expanded.value,
  }
})

const showEllipsis = computed(() => display.value.expandable && !display.value.expanded)

const showTruncatedMarker = computed(() =>
  display.value.expandable
    ? display.value.expanded && display.value.hardTruncated
    : display.value.truncated || display.value.hardTruncated,
)
</script>

<style lang="scss" scoped>
.review-richtext {
  // 纯文本分支继承外层 .review-content 的 pre-wrap 换行语义
  min-width: 0;
}

.review-richtext-html {
  // 富文本分支改为标准 HTML 空白折叠：换行由 p/br/li 等块级语义决定
  display: block;
  white-space: normal;
  overflow-wrap: anywhere;

  a {
    color: var(--el-color-primary);
  }
}

.review-richtext-toggle {
  margin-left: 4px;
  padding: 0;
  border: 0;
  background: none;
  color: inherit;
  font: inherit;
  cursor: pointer;
}

.review-richtext-ellipsis,
.review-richtext-truncated {
  color: inherit;
}
</style>
