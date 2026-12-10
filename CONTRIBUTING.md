# 在线购物系统 · 团队版本控制与 Git 协作规范

> 本文档依据课程[《5-版本控制与Git》](https://github.com/sebestp/coursewise/wiki/5-%E7%89%88%E6%9C%AC%E6%8E%A7%E5%88%B6%E4%B8%8EGit)整理，作为第 2 组源代码配置管理与多人并行协作的统一准则。

---

## 1. 配置主管与团队角色

- **配置主管（配置管理员）**：谭梓良（`@tanziliang2006-lang`），负责统一汇集各成员最新稳定代码、维护公共集成分支与发布主干、协调解决合并冲突及核查团队提交规范。
- **团队成员、GitHub 账号与专属开发分支对照表**：

| 成员姓名 | 姓名简称 | GitHub 账号 | 专属 `topic` 分支 | 角色定位 |
| --- | --- | --- | --- | --- |
| 范君豪 | `fjh` | `junhaofan5` | `topic/fjh` | 组长 / 开发 A |
| 戚航瑞 | `qhr` | `jerrf7y` | `topic/qhr` | 开发 B |
| 陈心冉 | `cxr` | `qingxu258` | `topic/cxr` | 开发 C |
| 谭梓良 | `tzl` | `tanziliang2006-lang` | `topic/tzl` | 配置主管 / 开发 D |
| 周展羽 | `zzy` | `hds556` | `topic/zzy` | 需求 / 测试 |

---

## 2. 三层分支结构与工作流水线

参照课程 Git 开发流程，本仓库建立长期协作主线 **`main` ← `develop` ← `topic/<成员简称>`**，代码按层逐级验证、向上合入：

| 分支名称 | 父分支 | 定位与职责 | 保护与合入要求 |
| --- | --- | --- | --- |
| **`main`** | — | **稳定发布主干**，始终保持可构建、可部署、可验收状态（当前对应第 5 次迭代验收基线 `v4.0.0`） | 不直接在其上日常开发，仅在阶段验收/回归全部通过后由 `develop` 通过 PR 合入并打版本标签（建议由仓库所有者 `hds556` 在 GitHub 开启分支保护） |
| **`develop`** | `main` | **团队集成分支**，用于汇集当前迭代各成员最新开发成果并执行集成与稳定性测试（已集成第 6 次迭代开发 A、开发 B 与开发 D 代码，122 条集成测试全部通过） | 通过 Pull Request 接收各成员 `topic/*` 分支的代码更新；合入后保留成员个人 `topic/*` 分支 |
| **`topic/<简称>`** | `develop` | **成员个人特性分支**，包含 `topic/fjh`、`topic/qhr`、`topic/cxr`、`topic/tzl`、`topic/zzy` 5 条 | 每位成员仅在自己的 `topic` 分支内完成功能实现与缺陷修复，自测通过后提 PR 合入 `develop` |
| **`hotfix/*`**（按需） | `main` | **生产紧急修复分支**，用于紧急线上缺陷修补 | 修复验证后须同时合回 `main` 与 `develop`，保证主干与集成分支同步 |

---

## 3. 成员克隆与日常协作流程（课程实践第 7–8 步）

### 3.1 初次配置 Git 身份（必做）

请务必将本地 Git 作者信息设置为**课程登记的本人真实 GitHub 用户名与绑定邮箱**，避免出现 `Codex` / `codex@openai.com` 等未匹配账号导致个人工作量与提交记录漏算：

```bash
git config --global user.name "<你的GitHub用户名>"
git config --global user.email "<你的GitHub绑定邮箱>"
git config --list
```

### 3.2 克隆仓库并切换到个人 `topic` 分支

```bash
git clone https://github.com/hds556/se-course-project.git
cd se-course-project
git fetch origin
git checkout -b topic/<你的简称> origin/topic/<你的简称>
```

### 3.3 日常开发、同步与提交 Pull Request

在自己的 `topic/<你的简称>` 分支中工作，建议每次开始新开发前及提 PR 前先同步一次 `develop` 最新进展：

```bash
# 1. 拉取远程更新并同步 develop 到当前个人分支
git fetch origin
git merge origin/develop

# 2. 运行全量集成测试，确认基线与自身改动均通过
.\mvnw.cmd test        # Linux/macOS 使用 ./mvnw test

# 3. 暂存、编写规范提交日志并推送到自己的远程 topic 分支
git status
git add <改动文件>
git commit -m "feat(模块): 简明中文或英文说明"
git push origin topic/<你的简称>
```

推送完成后，在 GitHub 发起 **`topic/<你的简称>` → `develop`** 的 Pull Request，写明涉及的需求号与自测结果，由配置主管/组长复核并确认测试通过后合入 `develop`（**合入时请保留个人 `topic` 分支，不要勾选 Delete branch**）。

> 说明：个人阶段汇报材料（如个人汇报 PPT、个人讲稿、仅个人留档的本地资料）由成员个人自行保管或在各自独立成果目录按需整理，**合入 `develop` 与 `main` 时仅合并功能代码、测试、构建与部署配置及团队公共文档**，避免覆盖团队公共 `README.md` 与 `文档/` 目录。

---

## 4. 个人 Git 规范（课程实践（2））

- **代码必须入库**：凡是代码与构建、部署、测试配置修改，均须提交到 GitHub 远程仓库。
- **保持连续提交**：开发阶段至少每天向远程个人分支提交推送一次，避免长期离线攒大提交或丢失进度。
- **认真编写提交日志**：推荐采用约定式提交格式 `<type>(<scope>): <subject>`（如 `feat(cart): ...`、`fix(catalog): ...`、`test(agent): ...`、`docs(git): ...`、`chore(deploy): ...`），避免使用 `Add files via upload` 等无意义说明。
- **禁止离线渠道传源码**：凡是展示与共享代码，一律从 GitHub 远程仓库拉取或查看，**严禁**通过 U 盘、移动硬盘、微信或 QQ 等途径私下传输源代码。
- **严禁提交敏感密钥与运行产物**：`SHOP_AGENT_API_KEY`、`SHOP_LLM_API_KEY` 等密钥严禁明文写入代码或配置；`application-local.properties`、`.env`、`*.db`、`target/`、`uploads/` 等已在 `.gitignore` 中排除，请使用 `deploy/.env.example` 作为配置模板并通过环境变量注入。

---

## 5. 版本标签（Tags / Releases）规范

配合课程阶段验收里程碑，本仓库统一使用语义化版本标签标记各阶段已验收的里程碑版本：

| 标签 | 目标基线 | 对应里程碑 |
| --- | --- | --- |
| `v1.0.0` | `First_accept` | 基线需求（第 1 次成果验收） |
| `v2.0.0` | `第三次报告_v2` | 挑战需求 A（第 2 次成果验收） |
| `v3.0.0` | `第四次测试成果物` | 挑战需求 B（第 3 次成果验收） |
| `v4.0.0` | `main` | 挑战需求 C（第 4 次成果验收 · 当前稳定主干） |
| `v5.0.0`（待第 6 次迭代合入 `main` 后） | `main` | 智能体接入迭代（全部开发与回归验收完成后由配置主管统一打标） |

---

## 6. 历史遗留分支归档说明

仓库早先在迭代 1–5 及第 6 次迭代初期形成的分支（包括 `First_accept`、`java_rebuild_lite`、`第三次报告_v2`、`第四次测试成果物`、`projectB`、`projectB-V2`、`projectCa`、`projectC2`、`projectC3`、`projectc4`、`projectC5`、`projectDa`、`projectDb`、`projectDd` 以及早期 `rebuild*` / `java_rebuild*` 等）**全部作为历史归档只读保留、不予删除**，以确保历次阶段性评审报告与成果验收 Wiki 中的引用链接以及全量工作量统计持续有效。

自本规范生效起，所有新功能开发、缺陷修复与集成回归统一在 **`topic/<成员简称>` → `develop` → `main`** 三层流水线上开展。
