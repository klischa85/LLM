#!/usr/bin/env python3
"""Regression guards for invariants that cannot be exercised by JVM unit tests.

Each guard corresponds to a historical bug whose root cause was structural
(Compose mounting, WebView lifecycle, GitHub Actions ordering, signing policy)
or platform-specific (Android cookies/WebView). Behavioural logic is covered by
Kotlin/JUnit and native tests; these checks keep the structural fixes in place.
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class GuardError(AssertionError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise GuardError(message)


def read(relative: str) -> str:
    path = ROOT / relative
    require(path.is_file(), f"missing file: {relative}")
    return path.read_text(encoding="utf-8")


def mask_kotlin(text: str) -> str:
    """Blank comments/strings while preserving offsets and newlines.

    Used only for brace matching; braces inside Kotlin string templates,
    raw strings and comments must not affect block ranges.
    """
    out = list(text)
    i = 0
    n = len(text)
    state = "code"
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if state == "code":
            if c == "/" and nxt == "/":
                state = "line_comment"
                out[i] = out[i + 1] = " "
                i += 2
                continue
            if c == "/" and nxt == "*":
                state = "block_comment"
                out[i] = out[i + 1] = " "
                i += 2
                continue
            if text.startswith('"""', i):
                state = "raw_string"
                out[i : i + 3] = "   "
                i += 3
                continue
            if c == '"':
                state = "string"
                out[i] = " "
                i += 1
                continue
            if c == "'":
                state = "char"
                out[i] = " "
                i += 1
                continue
            if c not in "{}":
                out[i] = " " if c != "\n" else "\n"
            i += 1
            continue
        if state == "line_comment":
            if c == "\n":
                state = "code"
                out[i] = "\n"
            else:
                out[i] = " "
            i += 1
            continue
        if state == "block_comment":
            if c == "*" and nxt == "/":
                out[i] = out[i + 1] = " "
                state = "code"
                i += 2
                continue
            if c != "\n":
                out[i] = " "
            i += 1
            continue
        if state == "raw_string":
            if text.startswith('"""', i):
                out[i : i + 3] = "   "
                state = "code"
                i += 3
                continue
            if c != "\n":
                out[i] = " "
            i += 1
            continue
        if state in ("string", "char"):
            quote = '"' if state == "string" else "'"
            if c == "\\":
                out[i] = " "
                if i + 1 < n:
                    out[i + 1] = " " if text[i + 1] != "\n" else "\n"
                i += 2
                continue
            if c == quote or c == "\n":
                out[i] = " " if c != "\n" else "\n"
                state = "code"
            elif c != "\n":
                out[i] = " "
            i += 1
            continue
    return "".join(out)


def block_ranges(text: str, header_pattern: str) -> list[tuple[int, int]]:
    masked = mask_kotlin(text)
    ranges: list[tuple[int, int]] = []
    for match in re.finditer(header_pattern, text, re.MULTILINE | re.DOTALL):
        open_at = match.end() - 1
        if open_at < 0 or masked[open_at] != "{":
            continue
        depth = 0
        end = -1
        for idx in range(open_at, len(masked)):
            ch = masked[idx]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    end = idx
                    break
        if end != -1:
            ranges.append((open_at, end))
    return ranges


def call_offsets(text: str, name: str) -> list[int]:
    return [m.start() for m in re.finditer(rf"\b{re.escape(name)}\s*\(", text)]


def require_calls_inside(text: str, call_name: str, header_pattern: str, description: str) -> None:
    ranges = block_ranges(text, header_pattern)
    require(ranges, f"{description}: conditional block was not found")
    calls = call_offsets(text, call_name)
    require(calls, f"{description}: call to {call_name} was not found")
    for offset in calls:
        require(
            any(start <= offset <= end for start, end in ranges),
            f"{description}: {call_name} must only be mounted inside the guarded block",
        )


def non_comment_lines(text: str) -> list[str]:
    return [
        line
        for line in text.splitlines()
        if not line.lstrip().startswith(("//", "*", "/*"))
    ]


def check_conditional_ui_mounts() -> None:
    chat = read("android/app/src/main/java/com/klischa/llmnotes/ui/ChatScreen.kt")
    require_calls_inside(
        chat,
        "AgentBrowserOverlay",
        r"if\s*\(\s*uiState\.isBrowserVisible\s*\)\s*\{",
        "hidden browser overlay must not intercept touches when closed",
    )
    require_calls_inside(
        chat,
        "DeepSeekHiddenHost",
        r"if\s*\([^)]*DEEPSEEK_WEB[^)]*!\s*uiState\.isDeepSeekWebVisible[^)]*\)\s*\{",
        "hidden DeepSeek host must be mounted only for the DEEPSEEK_WEB provider",
    )

    engine = read("android/app/src/main/java/com/klischa/llmnotes/browser/AgentBrowserEngine.kt")
    for token in ("MutableContextWrapper", "attachToHost", "detachFromHost", "baseContext ="):
        require(token in engine,
                f"browser engine must retain single WebView lifecycle guard: missing {token}")

    hidden_host = read("android/app/src/main/java/com/klischa/llmnotes/ui/DeepSeekHiddenHost.kt")
    for token in ("DeepSeekWebBridge.unbind(web)", "web.destroy()"):
        require(token in hidden_host,
                f"hidden DeepSeek host must release its WebView cleanly: missing {token}")


def check_webview_and_deepseek_invariants() -> None:
    host = read("android/app/src/main/java/com/klischa/llmnotes/ui/DeepSeekHiddenHost.kt")
    alpha_match = re.search(r"DEEPSEEK_HIDDEN_HOST_ALPHA\s*=\s*([0-9.]+)f", host)
    require(alpha_match is not None, "hidden DeepSeek host alpha constant is missing")
    alpha = float(alpha_match.group(1))
    require(0.0 < alpha <= 0.05, f"hidden host alpha must stay visible to the renderer, got {alpha}")
    require(".alpha(DEEPSEEK_HIDDEN_HOST_ALPHA)" in host, "hidden host must apply DEEPSEEK_HIDDEN_HOST_ALPHA")
    require("RENDERER_PRIORITY_IMPORTANT" in host, "hidden host must keep renderer priority important")

    screen = read("android/app/src/main/java/com/klischa/llmnotes/ui/DeepSeekWebScreen.kt")
    screen_code = "\n".join(non_comment_lines(screen))
    require("controller.configure(this)" in screen_code, "DeepSeek screen must use controller.configure")
    require(
        re.search(r"(?m)^\s*webViewClient\s*=", screen_code) is None,
        "DeepSeek screen must not overwrite WebViewClient (loses shouldOverrideUrlLoading)",
    )
    require("diagnoseBlankPage(" in screen_code,
            "DeepSeek screen must diagnose blank/WAF pages instead of hanging invisibly")

    controller = read("android/app/src/main/java/com/klischa/llmnotes/web/DeepSeekWebController.kt")
    controller_code = "\n".join(non_comment_lines(controller))
    require(
        "getBoundingClientRect" not in controller_code,
        "DeepSeek detection must not depend on geometry of the off-screen hidden WebView",
    )
    require("body.innerText" in controller_code, "DeepSeek page probe must keep body.innerText fallback")
    require("ds-button--primary" in controller_code, "DeepSeek submit must identify the primary button by class")
    require("ds-button--filled" in controller_code, "DeepSeek submit must require the filled primary button")
    require("DeepSeekWaitTracker" in controller_code, "waitForAnswer must use the shared wait state machine")
    require("buildWaitProbeScript" in controller_code, "wait probe must use the safe script builder")
    wait_start = controller.find("suspend fun waitForAnswer")
    require(wait_start != -1, "waitForAnswer function not found")
    wait_end = controller.find("class ToolPolicy", wait_start)
    require(wait_end != -1, "waitForAnswer function boundary not found")
    wait_body = controller[wait_start:wait_end]
    require("DeepSeekWaitTracker(" in wait_body, "waitForAnswer is not using DeepSeekWaitTracker")
    require("readWaitProbe(" in wait_body, "waitForAnswer must use the single combined JS probe")
    require("readLastAnswer(" not in wait_body, "waitForAnswer must not run a second JS extraction per poll")
    send_start = controller.find("suspend fun sendMessageChecked")
    require(send_start != -1, "sendMessageChecked function not found")
    send_body = controller[send_start : send_start + 2500]
    ready_pos = send_body.find("awaitPageReady(web)")
    seed_pos = send_body.find("seedPrompt(web, text)")
    require(ready_pos != -1 and seed_pos != -1 and ready_pos < seed_pos,
            "sendMessageChecked must await page rendering before seeding the prompt")
    require("DeepSeekWebLogic.submitFailureReason" in send_body,
            "submitPrompt result codes must be checked before waiting for delivery")
    require("DeepSeekWebLogic.sendProgress" in controller[send_start:],
            "sendMessageChecked must use the multi-evidence send progress policy")

    view_model = read("android/app/src/main/java/com/klischa/llmnotes/LLMViewModel.kt")
    require("DeepSeekWebBridge.isBound()" in view_model,
            "DeepSeek Web send must not require a logged-in cookie before opening the login fallback")
    require("DeepSeekWebBridge.isBound() && DeepSeekWebBridge.isLoggedIn" not in view_model,
            "a bound hidden WebView must be usable before the first login check")
    require("openWebFallback(" in view_model,
            "a missing hidden host/input must fall back to the visible DeepSeek login screen")


def check_download_and_agent_invariants() -> None:
    view_model = read("android/app/src/main/java/com/klischa/llmnotes/LLMViewModel.kt")
    require("McpManager.getCachedTools(getApplication())" in view_model,
            "chat turns must use cached MCP tools instead of blocking on discovery")
    require("McpManager.listTools(" not in view_model,
            "chat path must not call blocking MCP discovery on every turn")
    require("migrateProviderSelection(" in view_model,
            "provider migration must go through migrateProviderSelection")
    require("agentModeForProvider(prefs)" in view_model,
            "agent mode must be shared across all cloud providers")
    require("authorizeToolCall(" in view_model,
            "all tool execution paths must go through the shared authorization gate")
    require("permissionGate.clearChat(currentId)" in view_model,
            "clearChat must revoke permission grants for the recreated chat id")
    require("permissionGate.clearChat(chatId)" in view_model,
            "rollback/delete must revoke permission grants for the chat")

    controller = read("android/app/src/main/java/com/klischa/llmnotes/web/DeepSeekWebController.kt")
    require("confirmTool: suspend (AgentToolCall) -> Boolean = { false }" in controller,
            "DeepSeek web tool-loop must require a fail-closed confirmation callback")
    execute_pos = controller.find("AgentTools.execute(appContext, call)")
    deny_pos = controller.find("status=\\\"denied\\\"")
    require(deny_pos != -1 and execute_pos != -1 and deny_pos < execute_pos,
            "DeepSeek web tool-loop must check confirmation before executing a tool")

    mcp = read("android/app/src/main/java/com/klischa/llmnotes/McpManager.kt")
    require('startsWith("http://127.0.0.1")' not in mcp and 'startsWith("http://localhost")' not in mcp,
            "MCP endpoint validation must parse URI host, not prefix-match loopback")
    require("isValidHttpEndpoint(" in mcp and "instanceFollowRedirects = false" in mcp,
            "MCP must validate endpoints and refuse credential-forwarding redirects")

    api = read("android/app/src/main/java/com/klischa/llmnotes/api/OpenCodeClient.kt")
    require("customBaseUrlError(" in api,
            "custom OpenAI Base URL must be validated (HTTPS or exact loopback HTTP)")

    manifest = read("android/app/src/main/AndroidManifest.xml")
    require('usesCleartextTraffic="true"' not in manifest,
            "global cleartext traffic must stay disabled")
    require('networkSecurityConfig="@xml/network_security_config"' in manifest,
            "network security config must be wired into the manifest")

    key_store = read("android/app/src/main/java/com/klischa/llmnotes/security/SecureKeyStore.kt")
    require("deriveFallbackKey" not in key_store and "PREFIX_FALLBACK" not in key_store,
            "predictable ANDROID_ID key fallback must be removed")

    browser = read("android/app/src/main/java/com/klischa/llmnotes/browser/AgentBrowserEngine.kt")
    require("MIXED_CONTENT_COMPATIBILITY_MODE" not in browser,
            "browser must not allow mixed content")
    require("WebStorage.getInstance().deleteAllData()" not in browser,
            "browser cleanup must not wipe DeepSeek Web local storage")
    require("NetworkPolicy.isPublicHttpUrl(" in browser and "resolvesToPublicAddress(" in browser,
            "browser navigation must block private/local network targets")

    skills = read("android/app/src/main/java/com/klischa/llmnotes/SkillManager.kt")
    require("readBoundedBytes(" in skills,
            "skill import must bound the number of bytes read from a stream")


def check_legacy_local_labels_removed_and_local_models_absent() -> None:
    strings = read("android/app/src/main/res/values/strings.xml")
    layout = read("android/app/src/main/res/layout/widget_llm_minimal.xml")
    require("GGUF" not in strings, "legacy GGUF label leaked into strings.xml")
    require("GGUF" not in layout, "legacy GGUF label leaked into widget layout")
    require("Офлайн" not in layout, "legacy offline label leaked into widget layout")

    removed_files = [
        "android/app/src/main/java/com/klischa/llmnotes/LlamaBridge.kt",
        "android/app/src/main/java/com/klischa/llmnotes/GGUFDiagnosticsActivity.kt",
        "android/app/src/main/java/com/klischa/llmnotes/ModelCatalog.kt",
        "android/app/src/main/java/com/klischa/llmnotes/ModelDownloader.kt",
        "android/app/src/main/java/com/klischa/llmnotes/llm/LocalLlamaClient.kt",
        "android/app/src/main/java/com/klischa/llmnotes/llm/LocalModelInfo.kt",
        "android/app/src/main/java/com/klischa/llmnotes/ui/ModelStoreDialog.kt",
        "android/app/src/main/cpp/llama_jni.cpp",
        "android/app/src/main/cpp/gguf_preflight.cpp",
    ]
    for rel in removed_files:
        require(not (ROOT / rel).exists(), f"local-model artifact must stay removed: {rel}")

    main_dir = ROOT / "android/app/src/main/java"
    forbidden = (
        "LLMProviderType.LOCAL_GGUF",
        "LlamaBridge",
        "LocalLlamaClient",
        "LocalModelInfo",
        "ModelDownloader",
        "ModelCatalog",
        "ModelStoreDialog",
        "GGUFDiagnosticsActivity",
        "LLMFlags",
    )
    for path in main_dir.rglob("*.kt"):
        text = path.read_text(encoding="utf-8")
        for token in forbidden:
            require(re.search(rf"(?<![A-Za-z0-9_]){re.escape(token)}(?![A-Za-z0-9_])", text) is None,
                    f"local-model reference {token} leaked into {path.relative_to(ROOT)}")


def check_workflow_and_signing_guards() -> None:
    require(not (ROOT / "android/.github/workflows").exists(),
            "workflow files must live at repository root .github/workflows")

    release = read(".github/workflows/build-release.yml")
    signed = read(".github/workflows/build-signed.yml")
    gradle = read("android/app/build.gradle.kts")

    require("releaseTaskRequested" in gradle and "hasReleaseSigning" in gradle,
            "release builds must fail configuration when signing secrets are missing")
    require("signingConfigs.getByName(\"release\")" in gradle,
            "release build type must use the release signing config")

    ndk_pos = release.find("Configure Android SDK, NDK, and CMake")
    tinyasr_pos = release.find("Build tinyasr (arm64-v8a)")
    require(ndk_pos != -1 and tinyasr_pos != -1 and ndk_pos < tinyasr_pos,
            "tinyasr must be built after the Android NDK is configured")
    require(":app:assembleRelease" in release and ":app:testDebugUnitTest" in release
            and ":app:lintDebug" in release,
            "tag release workflow must build, run unit tests and Android lint")
    require("Android Debug" in release and "APK_CERT_SHA256" in release
            and "ANDROID_KEYSTORE_CERT_SHA256" in release,
            "release workflow must reject debug-signed APKs and verify the certificate")
    require(":app:assembleRelease" in signed and ":app:testDebugUnitTest" in signed,
            "signed workflow must build release and run unit tests")
    require("apksigner" in signed and "APK_CERT_SHA256" in signed,
            "signed workflow must verify the APK certificate")

    ci_path = ROOT / ".github/workflows/ci.yml"
    require(ci_path.is_file(), "dedicated CI workflow .github/workflows/ci.yml is missing")
    ci = ci_path.read_text(encoding="utf-8")
    require("pull_request" in ci and "push" in ci, "CI workflow must run on push and pull_request")
    require(":app:testDebugUnitTest" in ci, "CI workflow must run JVM unit tests")
    require(":app:lintDebug" in ci, "CI workflow must run Android lint")
    require("check_guards.py" in ci, "CI workflow must run the structural regression guard")
    require("run_native_tests.sh" in ci, "CI workflow must run native C++ tests")
    require("detekt" in ci, "CI workflow must run detekt static analysis")

    debug_files = [p for p in (ROOT / ".github/workflows").glob("*") if "debug" in p.name.lower()]
    require(not debug_files, f"temporary debug workflows must not be committed: {debug_files}")

    for rel in (".github/workflows/build-release.yml", ".github/workflows/build-signed.yml",
                ".github/workflows/build-voice.yml", ".github/workflows/ci.yml"):
        workflow = read(rel)
        lower = workflow.lower()
        require("llama.cpp" not in lower and "llama_cpp" not in lower and "patch_llama" not in lower,
                f"{rel} must not fetch or build llama.cpp (local models removed)")
        require("trust_remote_code" not in workflow, f"{rel} must not use trust_remote_code")
        for line in workflow.splitlines():
            stripped = line.strip()
            if stripped.startswith("- uses:") or stripped.startswith("uses:"):
                ref = stripped.split("uses:", 1)[1].strip().split()[0]
                require("@" in ref, f"{rel}: action reference without pin: {ref}")
                version = ref.rsplit("@", 1)[1]
                require(len(version) == 40 and all(c in "0123456789abcdef" for c in version),
                        f"{rel}: action must be pinned to a full commit SHA: {ref}")
        if "tinyasr" in lower:
            require("--branch main" not in workflow,
                    f"{rel} must not clone mutable tinyasr main branch")

    tinyasr_script = read("scripts/build_tinyasr.sh")
    require("TINYASR_REF:-39021c5372df3d311c9968583c60331e03ab097b" in tinyasr_script,
            "build_tinyasr.sh must pin an immutable tinyasr commit by default")
    require('--branch "$TINYASR_REF"' not in tinyasr_script,
            "build_tinyasr.sh must fetch the pinned commit, not a branch clone")

    cmake = read("android/app/src/main/cpp/CMakeLists.txt")
    require("llama_cpp" not in cmake and "llama_jni" not in cmake and "gguf_preflight" not in cmake,
            "CMake must not build local LLM sources")
    require("tinyasr_jni.cpp" in cmake, "CMake must keep only the tinyasr JNI bridge")


CHECKS = [
    ("conditional UI mounts", check_conditional_ui_mounts),
    ("WebView/DeepSeek invariants", check_webview_and_deepseek_invariants),
    ("download/agent invariants", check_download_and_agent_invariants),
    ("legacy local labels removed / local models absent", check_legacy_local_labels_removed_and_local_models_absent),
    ("workflow/signing guards", check_workflow_and_signing_guards),
]


def main() -> int:
    failed = False
    for name, fn in CHECKS:
        try:
            fn()
            print(f"PASS: {name}")
        except GuardError as exc:
            failed = True
            print(f"FAIL: {name}: {exc}", file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
