import { defineConfig } from 'vitepress'

const base = process.env.DOCS_BASE || '/'
const repo = 'https://github.com/GaBoron/SPW-Lyrics'
const group = (text: string, pages: Record<string, string>) => ({
  text,
  items: Object.entries(pages).map(([path, text]) => ({ text, link: '/' + path }))
})

export default defineConfig({
  lang: 'zh-CN',
  title: 'SPW Lyrics',
  description: '在椒盐音乐 Windows 版里找歌词、校准时间、整理歌曲，或接入自己的播放器。',
  base,
  cleanUrls: true,
  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: base + 'assets/spw-lyrics-logo.svg' }],
  ],
  markdown: {
    config(md) {
      // The notices are also shipped verbatim in the plugin, with repository-relative links.
      const normalize = md.normalizeLink
      md.normalizeLink = url => normalize(/^(LICENSE$|licenses\/|native\/)/.test(url)
        ? repo + '/blob/main/' + url : url)
    }
  },
  themeConfig: {
    logo: '/assets/spw-lyrics-logo.svg',
    nav: [
      { text: '使用指南', link: '/getting-started' },
      { text: '常见问题', link: '/faq' },
      { text: '开发指南', link: '/build' },
      { text: '接口示例', link: '/examples' },
      { text: '下载插件', link: repo + '/releases/latest' }
    ],
    sidebar: [
      group('播放第一首歌', {
        'getting-started': '安装和启用', search: '手动搜索与延迟调整', settings: '选词源，保留本地歌词',
        connect: '在其他窗口看歌词'
      }),
      group('编辑与批量处理', {
        edit: '改歌名、封面和歌词', timing: '跟着歌声打轴', auto: '自动生成逐字时间', batch: '一次整理多首歌'
      }),
      group('遇到问题', { 'faq': '按现象找办法', data: '找缓存，导出日志', privacy: '隐私条款' }),
      group('开发插件', {
        'build': '从源码构建并安装', pipeline: '跟着一首歌读代码', provider: '接入一个新词源',
        'alignment': '自动打轴算法', host: '接入宿主与写文件', checks: '回归检查与诊断', site: '维护本站'
      }),
      group('应用与插件接口', {
        examples: '选择接口，跑通示例', 'local-lyrics-api': '桌面应用读取歌词',
        'current-lyrics-api': '插件读取当前歌词', 'external-playback-api': '音源发布播放状态'
      }),
      group('许可与来源', { license: 'MIT 许可证', notices: '第三方声明' })
    ],
    socialLinks: [{ icon: 'github', link: repo }],
    outline: { level: [2, 3], label: '这一页' },
    docFooter: { prev: '上一篇', next: '下一篇' },
    sidebarMenuLabel: '目录', returnToTopLabel: '回到顶部', darkModeSwitchLabel: '切换深色模式',
    search: { provider: 'local', options: {
      miniSearch: {
        options: {
          tokenize: (text) => Array.from(new Intl.Segmenter('zh-CN', { granularity: 'word' }).segment(text))
            .filter(part => part.isWordLike)
            .map(part => part.segment)
        }
      },
      translations: {
      button: { buttonText: '搜索文档', buttonAriaLabel: '搜索文档' },
      modal: { noResultsText: '没有找到相关内容', resetButtonTitle: '清空搜索',
        footer: { selectText: '打开', navigateText: '切换', closeText: '关闭' } }
    } } },
    footer: { message: '<a href="' + base + 'license">MIT 许可证</a> · <a href="' + base + 'notices">第三方声明</a> · <a href="https://afdian.com/a/gaboron">赞助支持</a>' }
  }
})
