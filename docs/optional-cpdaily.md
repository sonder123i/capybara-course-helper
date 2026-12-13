# 今日校园可选插件

服务中心和插件中心的「发现」页提供今日校园 0.1.4。首次启用时查看权限说明，确认后打开「账号与学校」。已有同名插件时，请到「插件中心 → 已安装」管理原版本。学校网络授权和 Android 系统权限需要独立确认。

在插件详情中可停用所有入口与任务、撤销学校网络授权或卸载。停用保留已安装的插件。卸载后可再次从随包版本安装。可在服务中心清理本地数据，服务器端数据不会因此删除。卡皮巴拉未接入地图选点服务。

## 构建来源

上游 [插件开发包](https://plugins.hidisiwa.xyz/downloads/plugin-starter-v3.zip) 的 `plugins/cpdaily`，SDK 3.11.1，作者为 CPDaily native plugin contributors。下载的开发包 SHA-256 为 `93358a555a1068898a85b5e6d143a9b1b0399289656183b1272f45d93888cf9a`。

本地版在学校搜索中为“江西赣江职业技术学院”添加了“南昌工学院”别名，依据为[教育部设校通知](https://www.moe.gov.cn/srcsite/A03/s181/201104/t20110407_118675.html)。仅在旧名称和目录 ID 同时匹配且没有现名记录时补充搜索结果。登录仍使用目录原始记录，学校是否开通服务需另行确认。

重建时先将随包 cpdaily-source.zip 中的 src/school-catalog.ts 和 src/account-ui.ts 覆盖到开发包 plugins/cpdaily/src/。在开发包根目录使用 Node 24 和 npm 11，依次执行以下命令。

```sh
npm ci --ignore-scripts
npm ci --prefix host-api --ignore-scripts
node cli/index.mjs doctor
node cli/index.mjs check cpdaily
node cli/index.mjs scenario cpdaily
node --test --test-concurrency=2 "tests/cpdaily-*.test.mjs"
node cli/index.mjs submit-check cpdaily
node cli/index.mjs source-zip cpdaily
```

APK 内的 `assets/optional-services/` 包含本地构建包、源码压缩包和 GPL-3.0-only 许可证。此包没有上游签名，大小为 55,238 字节。重新打包时 ZIP 时间戳也会影响摘要。升级应重新检查源码和产物，更新 OptionalCampusService 中的摘要及测试，切勿修改外部导入验签策略。
