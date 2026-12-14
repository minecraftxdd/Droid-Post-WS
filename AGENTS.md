# Agent 入口

完整开发规则见 **[docs/agent/AGENTS.md](docs/agent/AGENTS.md)**，开始任何代码、配置或文档修改前请先完整阅读。

## 必须遵守

- 每次完成一个可交付改动后，先在本地 `git commit`，不要 `git push`；推送由用户执行。
- 页面 UI 必须遵循腾讯 [WeUI](https://github.com/Tencent/weui)，保持离线可用、零 CDN。
- 版本号由 git 提交数自动派生，禁止手写 `versionCode` / `versionName`。
- WS 回执按 gitee `ws-proxy` 逻辑用 `to` 配对，下发消息 ID 必须随机。
- 不提交密钥、jks、构建产物、日志；不覆盖用户未提交的改动。
