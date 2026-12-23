import axios from 'axios'
import {
  clearSourceApiToken,
  getSourceApiToken,
  requestSourceApiToken,
} from './sourceToken'

/** @type {string} localStorage保存自定义阅读http服务接口的键值 */
export const baseURL_localStorage_key = 'remoteUrl'
const SECOND = 1000
const protectedSourcePaths = new Set([
  'deleteBook',
  'getBookSourcesForManagement',
  'getBookSourceCheckStates',
  'startBookSourceCheck',
  'stopBookSourceCheck',
  'saveJsSource',
  'saveBookSource',
  'saveBookSources',
  'deleteBookSources',
  'saveRssSource',
  'saveRssSources',
  'deleteRssSources',
  'saveReplaceRule',
  'deleteReplaceRule',
  'testReplaceRule',
  'openLegacyReview',
  'runLegacyReview',
])
// 危险删除接口：即使「访问令牌保护」关闭，也必须索取并发送令牌（方案甲）。
const requireTokenPaths = new Set([
  'deleteBook',
  'deleteBookSources',
  'deleteRssSources',
  'deleteReplaceRule',
])

const ajax = axios.create({
  baseURL:
    import.meta.env.VITE_API ||
    localStorage.getItem(baseURL_localStorage_key) ||
    location.origin,
  timeout: 120 * SECOND,
})

ajax.interceptors.request.use(async config => {
  const path = new URL(
    config.url || '',
    config.baseURL || location.origin,
  ).pathname
  const endpoint = path.split('/').filter(Boolean).pop() || ''
  if (protectedSourcePaths.has(endpoint)) {
    const token =
      getSourceApiToken() ||
      (await requestSourceApiToken({
        requireToken: requireTokenPaths.has(endpoint),
      }))
    if (token) config.headers.set('X-Legado-Token', token)
  }
  return config
})

ajax.interceptors.response.use(response => {
  const errorMsg = response.data?.errorMsg
  if (typeof errorMsg === 'string' && errorMsg.includes('访问令牌')) {
    clearSourceApiToken()
  }
  return response
})

export default ajax
