// 搜索试读前已经保存了书籍，只有用户明确选择不加入时才请求移除。
// 返回 true 表示可以离开阅读页，false 表示留在当前页。
// 令牌弹窗被取消或关闭时不再尝试移除：书籍保留在书架，导航照常完成（P-03）。
export async function leaveTrialBook(book, confirm, deleteBook, storage) {
  let error
  while (true) {
    try {
      await confirm(
        error
          ? `${error} 关闭弹窗可继续阅读。`
          : `是否将《${book.name}》放入书架？`,
        error ? '未能确认移除结果' : '放入书架',
        {
          confirmButtonText: error ? '保留现状并退出' : '放入书架',
          cancelButtonText: error ? '重试移除' : '不加入',
          type: error ? 'warning' : 'info',
          distinguishCancelAndClose: true,
          closeOnHashChange: false,
        },
      )
      break
    } catch (action) {
      if (action !== 'cancel') return false
    }

    try {
      const { data } = await deleteBook(book)
      if (data.isSuccess === true) break
      error = data.errorMsg || '未能从书架移除该书。'
    } catch (reason) {
      // 删除请求在取令牌阶段被取消/关闭（ElMessageBox 以 'cancel'/'close' 拒绝）：
      // 视同保留书籍，不再重试，也不阻止导航。
      if (reason === 'cancel' || reason === 'close') break
      error = '移除请求出错，请检查网络及阅读服务。'
    }
  }
  book.isSeachBook = false
  storage.removeItem('isSeachBook')
  return true
}
