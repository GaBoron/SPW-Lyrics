# 维护文档站

使用 Node.js 24 和 npm。在仓库根目录执行以下命令，打开终端显示的本地地址。

```sh
npm ci
npm run docs:dev
```

## 添加一篇教程

1. 在 `docs/` 用小写英文单词命名 Markdown 文件，多个单词以短横线连接，用一级标题写明读者要完成的操作。开头说明从哪里进入、需要什么权限、是否修改文件。
2. 在 `docs/.vitepress/config.mts` 对应目录中添加入口。站内用相对路径链接 Markdown 文件，引用章节时检查构建后的标题锚点。
3. Windows 和 Linux 命令可用 `::: code-group` 切换。容易丢失数据的操作，把 `::: warning` 放在操作前。可运行示例优先直接引用仓库中的源文件。
4. 修改公开路径时，同步检查根目录、`examples` 和 `test` 下的 README。README 中的文档链接使用站点完整地址和 `.html` 后缀。

## 按发布路径预览

```powershell
$env:DOCS_BASE = "/SPW-Lyrics/"
npm run docs:build
npm run docs:preview
```

构建结果在 `docs/.vitepress/dist/`。检查首页、侧栏、搜索、代码示例和深层链接。推送到 main 后，文档工作流在 GitHub Actions 构建并部署到 [GitHub Pages](https://gaboron.github.io/SPW-Lyrics/)。可在 [Actions](https://github.com/GaBoron/SPW-Lyrics/actions/workflows/docs.yml) 查看构建和部署日志。
