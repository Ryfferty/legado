/**
 * 纯离线示范 JS 书源：所有数据都经 java.engineCall 调用 demo-source-tools。
 *
 * 导入方式：书源管理 → 本地导入（.js 文件），或把本文件全文粘贴到书源导入框。
 * 前置条件：先导入并启用 sample-packs/demo-source-tools/demo-source-tools.zip。
 * 本脚本不发起任何网络请求；search/getContent/getReview* 都会在宿主后台线程调用扩展包。
 */
var config = {
    bookSourceUrl: "https://demo.invalid/demo-engine-source",
    bookSourceName: "离线示范·JS 书源",
    bookSourceGroup: "扩展包示例",
    bookSourceType: 0,
    enabled: true,
    enabledExplore: false,
    bookSourceComment: "搜索、详情、目录、正文、段评均经 java.engineCall 调用 demo-source-tools；纯离线。",
    requiredPacks: ["demo-source-tools"]
};

var PACK_ID = "demo-source-tools";

/** 从 pack://<id>/<command>?arg=<百分号编码 JSON> 中取回 arg 对象。 */
function argFromPackUrl(url) {
    var marker = "?arg=";
    var index = String(url).indexOf(marker);
    if (index < 0) {
        throw "不是演示包的 pack:// 地址: " + url;
    }
    return JSON.parse(decodeURIComponent(String(url).substring(index + marker.length)));
}

/** 调用演示包命令并把 JSON 文本解析成对象；空结果视为显式错误。 */
function callPack(command, arg) {
    var result = java.engineCall(PACK_ID, command, JSON.stringify(arg || {}));
    if (result === null || result === undefined || result === "") {
        throw "扩展包 " + PACK_ID + " 未返回数据，请确认已安装并启用";
    }
    return JSON.parse(result);
}

/** 搜索：包返回 { books: [...] }，这里映射为 JS 书源约定的数组。 */
function search(key, page) {
    var data = callPack("search", { keyword: key, page: page, source: "engine" });
    var books = [];
    for (var i = 0; i < data.books.length; i++) {
        var book = data.books[i];
        books.push({
            name: book.name,
            author: book.author,
            bookUrl: book.bookUrl,
            tocUrl: book.tocUrl,
            coverUrl: book.coverUrl,
            intro: book.intro,
            kind: book.kind,
            lastChapter: book.lastChapter,
            wordCount: book.wordCount
        });
    }
    return books;
}

/** 可选：返回详情字段；tocUrl 留空时宿主会回退到 bookUrl。 */
function getBookInfo(book) {
    var info = callPack("book", argFromPackUrl(book.bookUrl));
    return {
        intro: info.intro,
        coverUrl: info.coverUrl,
        kind: info.kind,
        latestChapterTitle: info.lastChapter,
        tocUrl: info.tocUrl
    };
}

/** 目录：包返回章节数组，字段已符合 JS 书源协议。 */
function getChapters(book) {
    return callPack("chapters", argFromPackUrl(book.tocUrl || book.bookUrl));
}

/** 正文：先取纯文本，再让包做一次 HTML 加工。 */
function getContent(chapter, book, nextChapterUrl) {
    var raw = callPack("chapter", argFromPackUrl(chapter.url));
    var polished = callPack("polish", { text: raw.text });
    return polished.html;
}

/** 段评统计：返回 [{ paraIndex, count, paraData }]。 */
function getReviewSummary(chapter, book) {
    return callPack("reviews", { action: "summary" }).items;
}

/** 段评详情：返回 { items, nextPageUrl }；content 使用现有评论内容协议字段。 */
function getReviewDetail(chapter, book, paraIndex, paraData, page) {
    var data = callPack("reviews", {
        action: "detail",
        paraIndex: paraIndex,
        page: page
    });
    return { items: data.items, nextPageUrl: null };
}