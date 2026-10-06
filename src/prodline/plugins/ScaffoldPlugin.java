package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 新项目脚手架（62号《项目目录约定》+ 守护协议 §一 的通用实现）：
 *   scaffold.dirs    —— 生成标准验收目录树（幂等：已存在跳过）
 *   scaffold.keeper  —— 生成守护件：项目 keeper + boot.json + ASCII 启动器 + **两对**字节级副本
 *                       （boot.py↔boot_launcher_replica.py、{slug}_boot.py↔{slug}_boot_replica.py）
 *                       + 巡检任务安装脚本 install_task_{slug}.cmd（只生成，不代为安装）
 *
 * 一条命令接入新项目：prodline init --projectRoot <根> --slug <ascii名>
 * 纪律：slug 必须纯 ASCII（schtasks /TR GBK 坑）；生成物重复执行=覆盖（它们是生成物，
 * 手改会被冲掉——要改就去改模板/插件）。
 */
public final class ScaffoldPlugin implements Capability {

    private static final String[] ACCEPT_DIRS = {
            "编剧", "分镜", "角色卡", "角色库", "场景库", "道具定稿",
            "配音", "成片", "封面", "上传件", "阅读件", "90-归档-废弃",
    };
    private static final String[] RUNTIME_DIRS = {
            "产线/_project_data", "产线/_project_scripts", "产线/runs", "产线/_keeper_logs",
    };

    @Override public String name() { return "scaffold"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("scaffold.dirs", ScaffoldPlugin::dirs);
        ctx.registerAction("scaffold.keeper", ScaffoldPlugin::keeper);
    }

    // ── 目录树 ─────────────────────────────────────────────────────────────
    public static Capability.ActionResult dirs(Map<String, Object> args) {
        String rootArg = Json.strOr(args, "projectRoot", null);
        if (rootArg == null || rootArg.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 projectRoot"));
        }
        Path root = Path.of(rootArg);
        List<String> created = new ArrayList<>(), existing = new ArrayList<>();
        List<String> all = new ArrayList<>(List.of(ACCEPT_DIRS));
        for (String d : RUNTIME_DIRS) all.add(d);
        for (String d : all) {
            Path p = root.resolve(d);
            if (Files.isDirectory(p)) existing.add(d);
            else {
                try {
                    Files.createDirectories(p);
                    created.add(d);
                } catch (Exception e) {
                    return Capability.ActionResult.fail(Map.of("why", "建目录失败: " + d + " — " + e));
                }
            }
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("created", created);
        d.put("existing", existing);
        return Capability.ActionResult.pass(d);
    }

    // ── 守护三件套 ──────────────────────────────────────────────────────────
    // args: { projectRoot, repo, slug }
    public static Capability.ActionResult keeper(Map<String, Object> args) {
        String rootArg = Json.strOr(args, "projectRoot", null);
        String repoArg = Json.strOr(args, "repo", null);
        String slug = Json.strOr(args, "slug", null);
        if (rootArg == null || rootArg.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 projectRoot"));
        if (repoArg == null || repoArg.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 repo"));
        if (slug == null || slug.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 slug"));
        Path root = Path.of(rootArg);
        Path repo = Path.of(repoArg);
        if (!slug.matches("[a-zA-Z0-9_-]+")) {
            return Capability.ActionResult.fail(Map.of("why",
                    "slug 必须纯 ASCII 字母/数字/下划线/连字符（schtasks /TR GBK 坑）: " + slug));
        }
        try {
            Files.createDirectories(root.resolve("产线/_project_data"));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "建产线目录失败: " + e));
        }

        Map<String, Object> d = new LinkedHashMap<>();

        // ① 项目 keeper
        String keeperSrc = KEEPER_TEMPLATE
                .replace("{REPO}", repo.toString().replace("\\", "/"))
                .replace("{SLUG}", slug);
        Path keeper = root.resolve("产线/_restart_service.py");
        writeGenerated(keeper, keeperSrc, d, "keeper");

        // ② boot.json（defaults 非空——boot.py fail-closed 要求）
        String bootJson = "{\n  \"defaults\": [[\"--queue\", \"" + slug + "-ep1\"]],\n"
                + "  \"_note\": \"scaffold 生成；--queue 仅作记录：项目 keeper 对业务队列只报不拉（有限作业纪律）。\"\n}\n";
        writeGenerated(root.resolve("产线/_project_data/boot.json"), bootJson, d, "boot.json");

        // ③ ASCII 启动器（仓库内，真身）+ 字节级副本（项目内）
        String launcherSrc = LAUNCHER_TEMPLATE
                .replace("{REPO}", repo.toString().replace("\\", "/"))
                .replace("{SLUG}", slug)
                .replace("{PROJECT}", root.toString().replace("\\", "/"));
        Path launcher = repo.resolve(slug + "_boot.py");
        writeGenerated(launcher, launcherSrc, d, "launcher");
        Path replica = root.resolve("产线/" + slug + "_boot_replica.py");
        try {
            Files.copy(launcher, replica, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "副本复制失败: " + e));
        }
        d.put("replica", replica.toString());

        // ④ boot.py 的副本（keeper 的 REPLICAS 里还有这一对）
        //    漏了它 → 新项目 init 完第一次 --status 就报"副本不一致（恢复凭据失效）"rc=1：
        //    模板声明了两对副本，代码却只复制了一对。boot.py 是"真身"，必须在仓库里存在。
        Path bootReal = repo.resolve("boot.py");
        Path bootReplica = root.resolve("产线/boot_launcher_replica.py");
        try {
            if (!Files.isRegularFile(bootReal)) {
                return Capability.ActionResult.fail(Map.of("why",
                        "仓库缺少 boot.py（keeper 的恢复凭据要它）: " + bootReal));
            }
            Files.copy(bootReal, bootReplica, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "boot.py 副本复制失败: " + e));
        }
        d.put("bootReplica", bootReplica.toString());

        // ⑤ 巡检任务安装脚本（README「新项目接入」承诺可"双击装巡检任务"的落点）
        //    放仓库侧（纯 ASCII 路径）：schtasks /TR 经 ANSI 代码页解析，中文路径必被截断；
        //    本脚本内只出现 ASCII（python 与 repo 路径），项目中文根由 {slug}_boot.py 里的 PRODLINE_PROJECT 注入。
        //    python 绝对路径必须由调用方给出——协议面零盘符（引擎代码不许硬编码机器路径，T20 机判会红），
        //    且计划任务的运行环境没有 PATH 可依赖，所以宁可不生成也不猜。
        String pythonArg = Json.strOr(args, "python", "");
        Path installCmd = repo.resolve("install_task_" + slug + ".cmd");
        boolean withTaskCmd = pythonArg != null && !pythonArg.isBlank();
        if (withTaskCmd) {
            String taskName = slug.substring(0, 1).toUpperCase() + slug.substring(1) + "_Keeper";
            String cmdText = "@echo off\r\n"
                    + "rem " + slug + " keeper scheduled task (10-min patrol). ASCII-only /TR (GBK trap).\r\n"
                    + "rem Run once, by hand, as the logged-in user. Requires the python path below to exist.\r\n"
                    + "schtasks /Create /F /TN \"" + taskName + "\" /SC MINUTE /MO 10 /TR \""
                    + pythonArg.replace("\\", "/") + " "
                    + repo.toString().replace("\\", "/") + "/" + slug + "_boot.py --ensure\"\r\n"
                    + "schtasks /Query /TN \"" + taskName + "\"\r\n"
                    + "pause\r\n";
            writeGenerated(installCmd, cmdText, d, "installTask");
            d.put("taskName", taskName);
        } else {
            d.put("installTask", null);
            d.put("installTaskHint", "未给 --python → 未生成巡检任务脚本（计划任务环境无 PATH，不猜路径）；"
                    + "带 --python <python.exe 绝对路径> 重跑 init 即可生成 install_task_" + slug + ".cmd");
        }

        // 副本一致性是**恢复凭据**：不一致时 keeper 的 --status 会报"副本不一致"并 rc=1。
        // 旧实现只是把布尔塞进数据、PASS 不看它 ⇒ 副本字节不同也照旧返回 0（自报 md5 却没人判）；
        // 且两边都读不到时 ""=="" → "md5一致": true（假绿）。现在：读不到=null → FAIL，不一致 → FAIL。
        // 两对都要判（boot.py 那对曾整个漏掉复制，只判一对正是它漏网的原因）。
        List<String> mismatch = new ArrayList<>();
        String ml = md5(launcher), mr = md5(replica);
        if (ml == null || mr == null) mismatch.add(launcher + " <> " + replica + "（md5 读文件失败）");
        else if (!ml.equals(mr)) mismatch.add(launcher + " <> " + replica);
        String bl = md5(bootReal), br = md5(bootReplica);
        if (bl == null || br == null) mismatch.add(bootReal + " <> " + bootReplica + "（md5 读文件失败）");
        else if (!bl.equals(br)) mismatch.add(bootReal + " <> " + bootReplica);
        boolean same = mismatch.isEmpty();
        d.put("md5一致", same);
        if (!same) {
            d.put("why", "副本字节不一致（恢复凭据失效，keeper --status 会 rc=1）: " + String.join("; ", mismatch));
            return Capability.ActionResult.fail(d);
        }
        d.put("next", withTaskCmd
                ? "人工双击/执行 " + installCmd + " 装计划任务（10 分钟巡检）；装前先盘点是否已有旧守护"
                : "未生成 install_task_" + slug + ".cmd（需带 --python 重跑 init）；守护副本已全部就绪");
        return Capability.ActionResult.pass(d);
    }

    private static void writeGenerated(Path p, String content, Map<String, Object> d, String tag) {
        try {
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, content, StandardCharsets.UTF_8);
            d.put(tag, p.toString());
        } catch (Exception e) {
            throw new RuntimeException("写 " + tag + " 失败: " + e, e);
        }
    }

    /** 失败返回 null（不是空串）——空串会让"两边都读不到"退化成"md5 相等"的假绿。 */
    private static String md5(Path p) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            for (byte b : Files.readAllBytes(p)) md.update(b);
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ── 模板（生成物；{REPO}/{SLUG}/{PROJECT} 占位） ─────────────────────────
    static final String KEEPER_TEMPLATE = """
            #!/usr/bin/env python3
            # -*- coding: utf-8 -*-
            \"\"\"项目 keeper —— boot.py v2 新协议的项目侧实现（prodline-java scaffold 生成）。

            职责边界：只守护"服务"，不自动重启业务队列（有限作业纪律，死亡只报不拉）；
            ComfyUI 服务保活由 boot.py 层 ensure_comfyui() 负责（先于本项目执行）。
            \"\"\"
            from __future__ import annotations

            import argparse, hashlib, json, sys, time, urllib.request
            from pathlib import Path

            # 中文 Windows 控制台默认 cp936：print 里出现 ✗/⚠ 这类字符会 UnicodeEncodeError 直接崩
            # （keeper 由计划任务/InfraOps 直接跑，不经过 launcher 里那套 stdio 重配）→ 这里自己重配。
            for _s in (sys.stdout, sys.stderr):
                try:
                    _s.reconfigure(encoding="utf-8", errors="replace")
                except Exception:  # noqa: BLE001
                    pass

            LINE = Path(__file__).resolve().parent
            PROJECT = LINE.parent
            REPO = Path(r"{REPO}")
            LOG = LINE / "_keeper.log"

            REPLICAS = [
                (REPO / "boot.py", LINE / "boot_launcher_replica.py"),
                (REPO / "{SLUG}_boot.py", LINE / "{SLUG}_boot_replica.py"),
            ]

            def log_keeper(msg):
                stamp = time.strftime("%Y-%m-%d %H:%M:%S")
                try:
                    _rotate(LOG)
                    with open(LOG, "a", encoding="utf-8") as f:
                        f.write(f"[{stamp}] {msg}\\n")
                except OSError:
                    pass

            def _rotate(p, max_bytes=2 * 1024 * 1024):
                try:
                    if p.exists() and p.stat().st_size > max_bytes:
                        arc = p.parent / "archive"
                        arc.mkdir(exist_ok=True)
                        p.rename(arc / f"{p.stem}-{time.strftime('%Y%m%d-%H%M%S')}{p.suffix}")
                except OSError:
                    pass

            def _md5(p):
                h = hashlib.md5()
                with open(p, "rb") as f:
                    for c in iter(lambda: f.read(8192), b""):
                        h.update(c)
                return h.hexdigest()

            def comfyui_alive():
                url = "http://127.0.0.1:8188/system_stats"
                try:
                    cfg = json.loads((REPO / "comfyui_keepalive.json").read_text(encoding="utf-8"))
                    url = cfg.get("url", url)
                except Exception:
                    pass
                try:
                    with urllib.request.urlopen(url, timeout=5) as r:
                        return r.status == 200
                except Exception:
                    return False

            def ep_ledger_tail():
                runs = LINE / "runs"
                if not runs.is_dir():
                    return "无 runs 目录（尚未跑过工作流）"
                latest, t = None, -1.0
                for d in runs.iterdir():
                    f = d / "ledger.jsonl"
                    if f.is_file() and f.stat().st_mtime > t:
                        latest, t = f, f.stat().st_mtime
                if latest is None:
                    return "runs 目录为空"
                rows = [l for l in latest.read_text(encoding="utf-8").splitlines() if l.strip()]
                return f"{latest.parent.name} 最后一条: {(rows[-1] if rows else '(空)')[:120]}"

            def main(argv=None):
                ap = argparse.ArgumentParser(description="项目 keeper（只报不拉）")
                ap.add_argument("--status", action="store_true")
                ap.add_argument("--ensure", action="store_true")
                ap.add_argument("--queue", default="")
                ap.add_argument("--no-queue", action="store_true")
                ap.add_argument("--dry-run", action="store_true")
                a = ap.parse_args(argv)
                out = [f"comfyui={'存活' if comfyui_alive() else '不可达'}"]
                mis = []
                for real, replica in REPLICAS:
                    try:
                        if not real.is_file() or not replica.is_file():
                            mis.append(f"{real.name}<->{replica.name}(缺文件)")
                        elif _md5(real) != _md5(replica):
                            mis.append(f"{real.name}<->{replica.name}(md5 不一致)")
                    except OSError as exc:
                        mis.append(f"{real.name}<->{replica.name}({exc})")
                out.append("副本: 全部一致" if not mis else "副本不一致: " + "; ".join(mis))
                out.append("EP台账: " + ep_ledger_tail())
                if a.queue:
                    out.append(f"队列名记录: {a.queue}（不自动重启——有限作业纪律）")
                for l in out:
                    log_keeper(l)
                    print("  " + l)
                if mis:
                    print("✗ 副本不一致（恢复凭据失效）", file=sys.stderr)
                    return 1
                return 0

            # 直接当脚本跑时的入口：InfraOpsPlugin（infra.status/ensure/dryRun）就是
            # `python _restart_service.py --status` 这样**不经 boot.py** 调它的——
            # 没有这一行，python 只会定义 main() 后退出 0：门禁看到 rc=0 判 PASS，
            # 而体检/自愈其实什么都没做（"返回成功但事没发生"，本项目最贵的一类事故）。
            # 经 boot.py 以 importlib 加载时 __name__ != "__main__"，本块不会执行，互不影响。
            if __name__ == "__main__":
                sys.exit(main())
            """;

    static final String LAUNCHER_TEMPLATE = """
            #!/usr/bin/env python3
            \"\"\"{SLUG} keeper bootstrap -- ASCII-path launcher for the scheduled task.

            Why this file exists (see drama-pipeline-infra-ops skill):
              - schtasks /TR strings are decoded via the ANSI code page (GBK); any non-ASCII
                path passed through /TR is garbled, so the task command line must stay pure
                ASCII. The Chinese project root is therefore hardcoded HERE (Python reads
                source as UTF-8, which is safe) and injected via PRODLINE_PROJECT.
              - boot.py (same directory) is the generic, project-agnostic launcher.

            This file must stay byte-identical to its replica inside the project
            (产线/{SLUG}_boot_replica.py); the keeper's --status checks the match.
            \"\"\"
            from __future__ import annotations

            import importlib.util
            import os
            import sys
            import traceback
            from pathlib import Path

            _HERE = Path(__file__).resolve().parent
            BOOT_PY = _HERE / "boot.py"
            _ERRLOG = _HERE / "_boot_error_{SLUG}.log"

            os.environ["PRODLINE_PROJECT"] = r"{PROJECT}"

            for _s in (sys.stdout, sys.stderr):
                try:
                    _s.reconfigure(encoding="utf-8", errors="replace")
                except Exception:  # noqa: BLE001
                    pass


            def main() -> int:
                spec = importlib.util.spec_from_file_location("boot_mod", BOOT_PY)
                mod = importlib.util.module_from_spec(spec)
                sys.modules["boot_mod"] = mod
                spec.loader.exec_module(mod)
                return mod.main()


            if __name__ == "__main__":
                try:
                    sys.exit(main())
                except SystemExit:
                    raise
                except BaseException:  # noqa: BLE001
                    try:
                        _ERRLOG.write_text(traceback.format_exc(), encoding="utf-8")
                    except OSError:
                        pass
                    sys.exit(1)
            """;
}
