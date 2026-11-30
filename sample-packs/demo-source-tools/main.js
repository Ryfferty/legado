// demo-source-tools 包正文。
// 纯离线：不访问网络、不读写文件、不使用 KV，只返回固定演示数据并做文本加工。
// 语法保持 ES5，宿主 JS 运行时（Rhino 沙箱）不保证支持 ES6+ 语法。
var PACK_ID = "demo-source-tools";

var BOOKS = [
    {
        id: "offline-1",
        name: "离线山海志",
        author: "演示作者",
        kind: "示例,离线",
        intro: "一本完全由扩展包提供数据的离线演示书，用于验证 engineCall 与 pack:// 联动。",
        lastChapter: "第 3 章 归途",
        wordCount: "12000",
        chapters: [
            {
                title: "第 1 章 离线开场",
                paragraphs: [
                    "这是《离线山海志》的第一段。正文不来自任何网站，而是由扩展包 demo-source-tools 直接返回。",
                    "第二段用于演示正文加工：扩展包把每一段包进 p 标签，并追加一行加工标记。",
                    "第三段用于挂载段评：阅读器会在有评论的段落旁显示评论入口。"
                ]
            },
            {
                title: "第 2 章 包内路由",
                paragraphs: [
                    "第二章演示 pack:// 路由：详情、目录、正文都可以写成 pack:// 地址。",
                    "路由命令与 java.engineCall 共用同一套 source:true 准入规则，不会向包传递 Cookie 或请求头。"
                ]
            },
            {
                title: "第 3 章 归途",
                paragraphs: [
                    "第三章只有一段，用来验证目录与正文能按 index 取到正确内容。",
                    "读到这里说明离线搜索、详情、目录、正文、段评整条链路都已走通。"
                ]
            }
        ]
    },
    {
        id: "offline-2",
        name: "扩展包入门",
        author: "教程作者",
        kind: "教程,示例",
        intro: "配合 docs/pack-authoring.md 阅读的离线示例书，用来演示 JS 书源如何经 engineCall 取数据。",
        lastChapter: "第 2 章 发布",
        wordCount: "8000",
        chapters: [
            {
                title: "第 1 章 选择形态",
                paragraphs: [
                    "JS 包运行在 Rhino 沙箱里，适合纯计算、文本加工与轻量协议适配。",
                    "需要写包内 data/ 文件或使用 native 库时，再考虑 DEX/native 形态。"
                ]
            },
            {
                title: "第 2 章 发布",
                paragraphs: [
                    "发布就是把打包好的 zip 放到稳定链接，并告诉使用者核对来源与 SHA-256。",
                    "当前版本没有仓库索引与包签名，导入仍以本地文件为准。"
                ]
            }
        ]
    }
];

function packUrl(command, arg) {
    return "pack://" + PACK_ID + "/" + command + "?arg=" + encodeURIComponent(JSON.stringify(arg));
}

function findBook(arg) {
    var id = arg && arg.id ? String(arg.id) : "offline-1";
    for (var i = 0; i < BOOKS.length; i++) {
        if (BOOKS[i].id === id) return BOOKS[i];
    }
    return null;
}

// source 标记只用于给不同示例书源生成不同的 bookUrl/tocUrl，
// 避免两个书源引用同一本演示书时 SearchBook 主键（bookUrl）冲突。
function withSource(arg, sourceTag) {
    var value = { id: arg.id };
    if (sourceTag) value.source = sourceTag;
    if (arg.index !== undefined) value.index = arg.index;
    return value;
}

function bookSummary(book, sourceTag) {
    return {
        id: book.id,
        name: book.name,
        author: book.author,
        kind: book.kind,
        intro: book.intro,
        lastChapter: book.lastChapter,
        wordCount: book.wordCount,
        coverUrl: "",
        bookUrl: packUrl("book", withSource({ id: book.id }, sourceTag)),
        tocUrl: packUrl("chapters", withSource({ id: book.id }, sourceTag))
    };
}

function escapeHtml(text) {
    return String(text)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;");
}

function trimText(text) {
    return String(text).replace(/^\s+|\s+$/g, "");
}

// 段评内容协议：contentRule 返回该 JSON 字符串时，宿主解析为文本/时间/点赞/回复数。
function protocolContent(text, time, likeCount, replyCount, replyToName) {
    var value = {
        text: text,
        time: time,
        likeCount: likeCount,
        replyCount: replyCount
    };
    if (replyToName) value.replyToName = replyToName;
    return JSON.stringify(value);
}

globalThis.__packExports = {
    // 返回 {"keyword","page","total","books":[...]}
    search: function (arg) {
        var keyword = arg && arg.keyword ? String(arg.keyword) : "";
        var page = arg && arg.page ? Number(arg.page) : 1;
        var sourceTag = arg && arg.source ? String(arg.source) : "";
        if (!(page >= 1)) page = 1;
        var books = [];
        for (var i = 0; i < BOOKS.length; i++) {
            var book = BOOKS[i];
            if (keyword &&
                book.name.indexOf(keyword) < 0 &&
                book.author.indexOf(keyword) < 0) {
                continue;
            }
            books.push(bookSummary(book, sourceTag));
        }
        return { keyword: keyword, page: page, source: sourceTag, total: books.length, books: books };
    },

    // 返回单本书的详情字段（bookUrl/tocUrl 均为 pack:// 路由）
    book: function (arg) {
        var book = findBook(arg);
        if (!book) throw new Error("未知示例书: " + (arg && arg.id ? arg.id : ""));
        return bookSummary(book, arg && arg.source ? String(arg.source) : "");
    },

    // 返回章节数组：[{"title","url","isVip"}]
    chapters: function (arg) {
        var book = findBook(arg);
        if (!book) throw new Error("未知示例书: " + (arg && arg.id ? arg.id : ""));
        var sourceTag = arg && arg.source ? String(arg.source) : "";
        var chapters = [];
        for (var i = 0; i < book.chapters.length; i++) {
            chapters.push({
                title: book.chapters[i].title,
                url: packUrl("chapter", withSource({ id: book.id, index: i }, sourceTag)),
                isVip: false
            });
        }
        return chapters;
    },

    // 返回 {"id","index","title","text"}，text 为未加工的纯文本
    chapter: function (arg) {
        var book = findBook(arg);
        if (!book) throw new Error("未知示例书: " + (arg && arg.id ? arg.id : ""));
        var index = arg && arg.index !== undefined ? Number(arg.index) : 0;
        var chapter = book.chapters[index];
        if (!chapter) throw new Error("章节序号越界: " + index);
        return {
            id: book.id,
            index: index,
            title: chapter.title,
            // 不把章节标题拼进正文：阅读器会单独显示标题，正文只保留段落。
            text: chapter.paragraphs.join("\n\n")
        };
    },

    // 正文加工：按空行分段包 <p>，转义 HTML，并追加一行可核对的加工标记
    polish: function (arg) {
        var text = arg && arg.text ? String(arg.text) : "";
        var lines = text.split(/\n+/);
        var paragraphs = 0;
        var html = "";
        for (var i = 0; i < lines.length; i++) {
            var line = trimText(lines[i]);
            if (!line) continue;
            paragraphs++;
            html += "<p>" + escapeHtml(line) + "</p>\n";
        }
        if (paragraphs === 0) throw new Error("正文为空，无法加工");
        html += "<hr><p>（示例正文由扩展包 " + PACK_ID + " 离线加工）</p>";
        return { html: html, paragraphs: paragraphs, source: PACK_ID };
    },

    // 订阅示例：返回 {"title","items":[{"id","title","link","pubDate","description","image"}]}
    feed: function (arg) {
        var channel = arg && arg.channel ? String(arg.channel) : "demo";
        return {
            channel: channel,
            title: "离线订阅示例",
            items: [
                {
                    id: "news-1",
                    title: "扩展包框架：把能力装进一个文件",
                    pubDate: "2026-11-28",
                    description: "订阅列表同样可以来自扩展包，条目链接是 pack:// 路由。",
                    image: "",
                    link: packUrl("article", { id: "news-1" })
                },
                {
                    id: "news-2",
                    title: "书源联动：engineCall 与 pack:// 的分工",
                    pubDate: "2026-11-27",
                    description: "需要返回值时用 engineCall，需要把包结果当抓取响应时用 pack://。",
                    image: "",
                    link: packUrl("article", { id: "news-2" })
                }
            ]
        };
    },

    // 订阅正文：返回 {"id","title","text"}
    article: function (arg) {
        var id = arg && arg.id ? String(arg.id) : "news-1";
        if (id === "news-2") {
            return {
                id: id,
                title: "书源联动：engineCall 与 pack:// 的分工",
                text:
                    "engineCall 适合在规则 JS 或 JS 书源函数里同步取一段 JSON。\n\n" +
                    "pack:// 适合直接把包命令的结果当成一次抓取响应，交给既有规则链解析。\n\n" +
                    "两者共用 source:true 导出声明与 SOURCE_COMMANDS 能力，错误码也一致。"
            };
        }
        return {
            id: id,
            title: "扩展包框架：把能力装进一个文件",
            text:
                "扩展包由 manifest 与 JS/DEX/native 组件组成，导入后只登记元数据。\n\n" +
                "首次调用才加载组件；页面按访问构建，卸载撤销注册。\n\n" +
                "这个订阅示例不访问网络，所有条目与正文都来自演示包本身。"
        };
    },

    // 段评数据：action=summary 返回统计，action=detail 返回详情（现有评论协议字段）
    reviews: function (arg) {
        var action = arg && arg.action ? String(arg.action) : "summary";
        if (action === "summary") {
            return {
                action: "summary",
                items: [
                    { paraIndex: 1, count: 2, paraData: "p1" },
                    { paraIndex: 2, count: 1, paraData: "p2" }
                ]
            };
        }
        if (action === "detail") {
            var paraIndex = arg && arg.paraIndex !== undefined ? Number(arg.paraIndex) : 1;
            var page = arg && arg.page ? Number(arg.page) : 1;
            var items = [
                    {
                        id: "review-1",
                        name: "读者甲",
                        avatar: "",
                        badge: ["置顶"],
                        content: protocolContent(
                            "第一段写得很稳，离线也能有段评。",
                            "2026-11-28 10:00",
                            3,
                            1
                        ),
                        replies: [
                            {
                                id: "review-1-r1",
                                name: "读者乙",
                                avatar: "",
                                badge: ["回复"],
                                content: protocolContent(
                                    "同意，第二段也不错。",
                                    "2026-11-28 10:05",
                                    1,
                                    0,
                                    "读者甲"
                                )
                            }
                        ]
                    },
                    {
                        id: "review-2",
                        name: "读者丙",
                        avatar: "",
                        badge: [],
                        content: protocolContent(
                            "演示数据结束，期待下一章。",
                            "2026-11-28 11:00",
                            0,
                            0
                        ),
                        replies: []
                    }
            ];
            // 与 summary 的 count 对齐：paraIndex=1 两条，paraIndex=2 一条。
            if (paraIndex === 2) items = [items[1]];
            return {
                action: "detail",
                paraIndex: paraIndex,
                page: page,
                items: items
            };
        }
        throw new Error("未知段评动作: " + action);
    }
};