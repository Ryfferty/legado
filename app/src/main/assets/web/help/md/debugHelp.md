# 书源调试

* 调试搜索>>输入关键字，如：
```
系统
```
* 调试发现>>输入发现URL，如：
```
月票榜::https://www.qidian.com/rank/yuepiao?page={{page}}
```
* 调试详情页>>输入详情页URL，如：
```
https://m.qidian.com/book/1015609210
```
* 调试目录页>>输入目录页URL，如：
```
++https://www.zhaishuyuan.com/read/30394
```
* 调试正文页>>输入正文页URL，如：
```
--https://www.zhaishuyuan.com/chapter/30394/20940996
```

## 直接调试说明

* `++目录页地址` 与 `--正文页地址` 优先于搜索关键字、详情页绝对地址和 `::` 发现页判断，地址中包含 `::` 时也能直接调试。
* JS 书源直接调试时，应用会按输入的地址构造书籍/章节上下文：`book.name`（以及正文调试时的 `chapter.title`）为“调试”，`book.bookUrl`、`book.tocUrl`、`chapter.url`、`chapter.baseUrl`、`chapter.bookUrl` 均为该地址，`book.originName` 为当前书源名称，`book.type` 按书源类型设置；无需先调试搜索或详情页即可在 `getChapters`/`getContent` 中读取。
* 规则书源保持原有行为：`++` 只设置目录页地址，`--` 只设置正文页地址，不额外填充书籍信息。
* JS 书源直接调试正文页时，临时章节的元数据不会写回书架中同地址的章节记录。
