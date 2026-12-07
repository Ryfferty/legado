<template>
  <!--
    纯文本分支：Vue 转义插值，含 < 与 &lt; 一律字面显示（旧数据零改动）。
    富文本分支：content 为服务端解析层（jsoup）净化后的规范化 HTML，
    此处仅按同一张白名单做 DOMPurify 防御性二道净化后渲染。
  -->
  <span v-if="isHtml" class="review-richtext review-richtext-html" v-html="sanitizedHtml"></span>
  <span v-else class="review-richtext">{{ content }}</span>
</template>

<script setup lang="ts">
import DOMPurify from 'dompurify'
import {
  REVIEW_FORMAT_HTML,
  sanitizeReviewRichText,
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

const sanitizedHtml = computed(() => {
  if (!isHtml.value || !props.content) return ''
  return sanitizeReviewRichText(props.content, purify)
})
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
</style>
