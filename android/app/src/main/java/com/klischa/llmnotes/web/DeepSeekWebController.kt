package com.klischa.llmnotes.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.agent.ContextBuilder
import com.klischa.llmnotes.agent.TextToolProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Обёртка над WebView официального веб-чата DeepSeek (провайдер без API-ключа).
 *
 * Сознательно НЕ переиспользует AgentBrowserEngine: тот является object с единственным
 * shared WebView и собственными WebViewClient, поэтому два экрана конфликтовали бы.
 *
 * С версии v1.4.7 умеет вести tool-loop: ответ модели разбирается на вызовы
 * инструментов тем же парсером, что и в нативном режиме агента (AgentTools),
 * результаты возвращаются в чат следующим сообщением.
 */
class DeepSeekWebController(private val appContext: Context) {

    companion object {
        const val HOME_URL = "https://chat.deepseek.com"
        private const val HOST = "chat.deepseek.com"
        private const val TAG = "DeepSeekWeb"
        private const val POLL_INTERVAL_MS = 400L
        /** Предохранитель на один вызов JS: колбэк evaluateJavascript может не прийти. */
        private const val EVAL_TIMEOUT_MS = 12_000L
        const val STABLE_MS = 2_500L
        const val HARD_STABLE_MS = 6_000L
        const val TIMEOUT_MS = 180_000L
        const val MAX_OBSERVATION_CHARS = 6_000
        /** Инструменты, включённые по умолчанию: только чтение, без записи и Termux. */
        val DEFAULT_SAFE_TOOLS: Set<String> =
            setOf("list_dir", "read_file", "search_files", "file_info")

        /** Полный список канонических инструментов, доступных в tool-loop. */
        val ALL_TOOLS: List<String> = listOf(
            "list_dir", "read_file", "search_files", "file_info", "mkdir",
            "write_file", "edit_file", "move_file", "delete_file", "run_termux",
            "browser_search", "browser_open", "browser_read", "browser_click",
            "browser_type", "browser_scroll", "browser_back", "browser_screenshot",
            "browser_eval_js"
        )

        /** Вставка текста в textarea с обходом React-контроля значения. */
        private val SEED_INPUT_JS = """
        (function(){
          const ta = document.querySelector('textarea');
          if (!ta) return false;
          const val = %s;
          function setNative(el, v) {
            const proto = window.HTMLTextAreaElement.prototype;
            const desc = Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) desc.set.call(el, v); else el.value = v;
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
          }
          ta.focus();
          setNative(ta, val);
          // React часто игнорирует нативный сеттер: пробуем вставку через execCommand
          // и событие paste, иначе поле остаётся пустым и отправлять нечего.
          if (!(ta.value || '').length) {
            try { document.execCommand('insertText', false, val); } catch (e) {}
          }
          if (!(ta.value || '').length) {
            try {
              const dt = new DataTransfer();
              dt.setData('text/plain', val);
              ta.dispatchEvent(new ClipboardEvent('paste', {
                clipboardData: dt, bubbles: true, cancelable: true
              }));
            } catch (e) {}
          }
          return (ta.value || '').length > 0;
        })()
    """


        /** Состояние страницы после отправки: число ответов, генерация, черновик. */
        private val SUBMIT_CHECK_JS = """
            (function(){
              const md = document.querySelectorAll('[class*="ds-markdown"]');
              const nodes = Array.from(document.querySelectorAll('div[role="button"], button'));
              const ta = document.querySelector('textarea');
              const draft = ta ? (ta.value || '') : '';
              const lastMd = md.length ? (md[md.length - 1].innerText || '') : '';

              // Кнопка Stop на chat.deepseek.com не содержит слова stop ни в классе,
              // ни в aria-label (он пуст у всех кнопок). Её выдаёт квадратная иконка:
              // svg с rect и без path. Раньше busy не становился true никогда,
              // поэтому живой ответ считался неудачной отправкой.
              let busy = false;
              for (const n of nodes) {
                const svg = n.querySelector('svg');
                if (!svg) continue;
                if (svg.querySelector('rect') && !svg.querySelector('path')) { busy = true; break; }
              }
              // Кнопка отправки активна, если primary-кнопка не помечена disabled.
              let sendReady = false;
              for (const n of nodes) {
                const c = (n.className || '').toString();
                if (c.indexOf('ds-button--primary') < 0) continue;
                if (c.indexOf('disabled') >= 0) continue;
                sendReady = true; break;
              }
              return JSON.stringify({
                answers: md.length,
                lastLen: lastMd.length,
                busy: busy,
                draftLen: draft.length,
                sendReady: sendReady,
                vis: document.visibilityState || '',
                url: (location.href || '').slice(0, 80),
                textLen: (document.body ? (document.body.innerText || '').length : 0)
              });
            })()
"""

        /**
         * Нажатие кнопки отправки.
         *
         * Почему не по aria-label: проверено на живой странице chat.deepseek.com —
         * у всех 81 кнопки атрибут aria-label пуст, поэтому ветка поиска по подписи
         * не срабатывала никогда.
         *
         * Почему не по координатам: в фоновом WebView (alpha 0f, offset -10000dp)
         * геометрия вырождается, все расстояния становятся равны нулю и «ближайшей»
         * оказывается первая кнопка в списке (меню в шапке). Клик уходил в пустышку,
         * но код всё равно возвращал 'click', а вызывающая сторона считала отправку
         * состоявшейся — отсюда повторяющееся "FAIL submitted=true" в логе.
         *
         * Единственный устойчивый признак кнопки отправки — её классы
         * ds-button--primary + ds-button--filled; у заблокированной добавляется
         * ds-button--disabled (на живой странице такая ровно одна, и после вставки
         * текста класс снимается).
         *
         * Коды: click — нажали, enter — отправили синтетическим Enter,
         * disabled — кнопка заблокирована, no-input / no-button — нечего нажимать.
         */
        private val SUBMIT_JS = """
            (function(){
              const ta = document.querySelector('textarea');
              if (!ta) return 'no-input';
              const nodes = Array.from(document.querySelectorAll('div[role="button"], button'));
              const senders = nodes.filter(function(n){
                const c = (n.className || '').toString();
                return c.indexOf('ds-button--primary') >= 0 && c.indexOf('ds-button--filled') >= 0;
              });
              const enabled = senders.find(function(n){
                return (n.className || '').toString().indexOf('ds-button--disabled') < 0;
              });
              if (enabled) { enabled.click(); return 'click'; }
              if (senders.length) return 'disabled';
              const ev = new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true, cancelable:true});
              ta.focus();
              ta.dispatchEvent(ev);
              return 'enter';
            })()
        """


        /**
         * Один опрос на цикл ожидания: текст ответа, длина body и признак генерации.
         *
         * Зачем заменили пару EXTRACT_JS + GENERATING_JS: два evaluateJavascript на
         * каждый опрос не укладывались в таймаут при стриминге, обещание не
         * резолвилось, текст читался как пустой (len=0 на всех опросах).
         *
         * Второй заслон: если блоки ответа не нашлись по классам, текст берётся из
         * body.innerText как хвост после предыдущего ответа (BASE) или после самого
         * вопроса (SENT). Тогда ответ читается даже при смене разметки DeepSeek.
         */
        private val WAIT_PROBE_JS = """
            (function(){
              const BASE_RAW = __BASE__;
              const SENT_RAW = __SENT__;
              let txt = '';
              const sels = ['[class*="ds-markdown"]', '[class*="markdown"]', '[class*="message"]'];
              for (const sel of sels) {
                try {
                  const n = document.querySelectorAll(sel);
                  if (n.length) {
                    const t = (n[n.length - 1].innerText || '').trim();
                    if (t.length > 1) { txt = t; break; }
                  }
                } catch (e) {}
              }
              const body = document.body ? (document.body.innerText || '') : '';
              if (txt.length < 2 && body) {
                let cut = -1;
                let cutLen = 0;
                if (BASE_RAW && BASE_RAW.length > 1) {
                  const i = body.lastIndexOf(BASE_RAW);
                  if (i >= 0) { cut = i; cutLen = BASE_RAW.length; }
                }
                if (cut < 0 && SENT_RAW && SENT_RAW.length > 1) {
                  const i = body.lastIndexOf(SENT_RAW);
                  if (i >= 0) { cut = i; cutLen = SENT_RAW.length; }
                }
                if (cut >= 0) txt = body.slice(cut + cutLen).trim();
              }
              let gen = false;
              try {
                const nodes = document.querySelectorAll('div[role="button"], button');
                for (const n of nodes) {
                  const svg = n.querySelector('svg');
                  if (svg && svg.querySelector('rect') && !svg.querySelector('path')) { gen = true; break; }
                }
              } catch (e) {}
              return JSON.stringify({ t: txt, len: body.length, gen: gen });
            })()
        """

        /** Извлечение текста последнего ответа ассистента: три стратегии по очереди. */
        private val EXTRACT_JS = """
            (function(){
              const tries = [
                () => document.querySelectorAll('[class*="ds-markdown"]'),
                () => document.querySelectorAll('[class*="markdown"]'),
                () => document.querySelectorAll('[class*="message"]')
              ];
              for (const pick of tries) {
                try {
                  const nodes = pick();
                  if (nodes && nodes.length) {
                    const t = nodes[nodes.length - 1].innerText;
                    if (t && t.trim().length > 1) return t.trim();
                  }
                } catch (e) {}
              }
              return '';
            })()
        """
    }

    private val cookies: CookieManager get() = CookieManager.getInstance()

    /** Универсальный запуск JS в WebView с обязательным переключением на main-поток. */
    private suspend fun evalJs(
        web: WebView,
        script: String,
        timeoutMs: Long = EVAL_TIMEOUT_MS
    ): String? = withTimeoutOrNull(timeoutMs) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    web.evaluateJavascript(script) { r -> if (cont.isActive) cont.resume(r) }
                }.onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    /** Диагностический лог в общий каталог: читается без root и adb. */
    private fun diag(msg: String) {
        runCatching {
            val f = java.io.File("/storage/emulated/0/Download/llmnotes_deepseek.log")
            if (f.length() > 512_000L) f.delete()
            f.appendText(System.currentTimeMillis().toString() + " " + msg + "\n")
        }
    }

    /** Расширенное состояние фоновой страницы: видно, что именно видит невидимый WebView. */
    private suspend fun diagState(web: WebView, tag: String) {
        val st = readSubmitState(web)
        if (st == null) {
            // Раньше здесь печаталось answers=-1 … url=? — сбой JS-моста выглядел
            // как «нули», и настоящая причина терялась. Теперь это явный маркер.
            diag("state[" + tag + "]: JS-мост не ответил (null) — WebView занят или страница не отрисована")
            return
        }
        diag(
            "state[" + tag + "]: answers=" + st.answers +
                " busy=" + st.busy +
                " draftLen=" + st.draftLen +
                " sendReady=" + st.sendReady +
                " vis=" + st.vis +
                " textLen=" + st.textLen +
                " url=" + st.url
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(
        web: WebView,
        onPageFinished: (WebView, String?) -> Unit = { _, _ -> }
    ) {
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            // убираем маркер "wv": снижает шанс антибот-проверок
            userAgentString = userAgentString.replace("; wv", "")
        }
        web.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        // Внутренние адреса остаются в WebView (включая узел антибот-проверки awswaf),
        // внешние уходят в системный браузер. Экран обязан пользоваться именно этим
        // configure(): раньше он перезаписывал webViewClient и терял обработчик переходов.
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val host = request.url.host ?: return false
                val internal = host == HOST || host.endsWith(".deepseek.com") ||
                    host.endsWith("google.com") || host.endsWith("gstatic.com") ||
                    host.endsWith("cloudflare.com") || host.endsWith("awswaf.com")
                if (internal) return false
                openExternally(request.url.toString())
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                onPageFinished.invoke(view, url)
            }
        }
    }

    /** Открывает адрес в системном браузере. true — если переход состоялся. */
    fun openExternally(url: String): Boolean = runCatching {
        appContext.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)

    /**
     * Проверяет, отрисовался ли настоящий интерфейс чата.
     * Возвращает код причины, если страница пустая или под антибот-заглушкой:
     * "waf", "challenge", "empty", "error"; пустая строка — страница в порядке;
     * null — не удалось опросить страницу.
     */
    suspend fun diagnoseBlankPage(web: WebView): String? {
        val js = """
            (function(){
              try {
                if (document.getElementById('challenge-container')) return 'waf';
                var b = document.body;
                if (!b) return 'empty';
                var t = (b.innerText || '').trim();
                if (!t) return 'empty';
                if (/just a moment|checking your browser|verify you are human/i.test(t)) return 'challenge';
                if (document.querySelector('textarea')) return '';
                if (t.length < 40) return 'empty';
                return '';
              } catch (e) { return 'error'; }
            })()
        """.trimIndent()
        val raw = evalJs(web, js) ?: return null
        val code = raw.removeSurrounding("\"").trim()
        return code.takeIf { it != "null" }
    }

    /** Сессия DeepSeek хранится в HttpOnly-cookie, поэтому читаем её только через CookieManager. */
    fun isLoggedIn(): Boolean {
        val raw = cookies.getCookie("https://$HOST") ?: return false
        return raw.split(";").any { part ->
            val name = part.substringBefore('=').trim()
            name.contains("session", ignoreCase = true) &&
                part.substringAfter('=', "").trim().isNotEmpty()
        }
    }

    fun persistCookies() {
        runCatching { cookies.flush() }
    }

    /**
     * Готово ли поле ввода к приёму текста.
     * Нужно невидимому хосту: проверяем только наличие и доступность textarea,
     * без геометрии — скрытый WebView может быть отрисован за пределами экрана,
     * и getBoundingClientRect() там даёт нули, хотя DOM полностью живой.
     */
    suspend fun isInputReady(web: WebView): Boolean {
        val js = """
            (function(){
              if (document.readyState !== 'complete') return false;
              var ta = document.querySelector('textarea');
              if (!ta) return false;
              return !ta.disabled && !ta.readOnly;
            })()
        """.trimIndent()
        val raw = evalJs(web, js) ?: return false
        return raw.removeSurrounding("\"").trim() == "true"
    }

    fun navigateHome(web: WebView) = web.loadUrl(HOME_URL)

    /** Вставляет исходный промпт в поле ввода веб-чата (если оно уже отрисовано). */
    suspend fun seedPrompt(web: WebView, prompt: String): Boolean {
        if (prompt.isBlank()) return false
        val quoted = JSONObject.quote(prompt)
        val js = SEED_INPUT_JS.trimIndent().replace("%s", quoted)
        val res = evalJs(web, js)
        return res?.trim() == "true"
    }

    /**
     * Нажимает кнопку отправки и возвращает код результата:
     * "click" — кнопка нажата, "enter" — отправлено синтетическим Enter,
     * "disabled" — кнопка отправки заблокирована, "no-input" / "no-button" —
     * нажимать нечего. Разделение важно: раньше любой клик (даже по чужой
     * кнопке) давал true, и вызывающая сторона не могла отличить отправку
     * от промаха.
     */
    suspend fun submitPrompt(web: WebView): String {
        val res = evalJs(web, SUBMIT_JS.trimIndent())
        return res?.removeSurrounding("\"")?.trim().orEmpty()
    }

    /** Итог отправки сообщения в веб-чат: причина отказа видна пользователю. */
    data class SubmitReport(val ok: Boolean, val reason: String = "")

    private data class SubmitState(
        val answers: Int,
        val busy: Boolean,
        val draftLen: Int,
        val lastLen: Int = 0,
        val sendReady: Boolean = false,
        val vis: String = "",
        val url: String = "",
        val textLen: Int = 0
    )

    private suspend fun readSubmitState(web: WebView): SubmitState? {
        val raw = evalJs(web, SUBMIT_CHECK_JS.trimIndent()) ?: return null
        val json = raw.removeSurrounding("\"")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
        return runCatching {
            val o = JSONObject(json)
            SubmitState(
                answers = o.optInt("answers"),
                busy = o.optBoolean("busy"),
                draftLen = o.optInt("draftLen"),
                lastLen = o.optInt("lastLen"),
                sendReady = o.optBoolean("sendReady"),
                vis = o.optString("vis"),
                url = o.optString("url"),
                textLen = o.optInt("textLen")
            )
        }.getOrNull()
    }

    /**
     * Ждёт, пока страница веб-чата реально отрисуется.
     *
     * Симптом из логов 1.4.15: textLen=61-62 символа — это пустой каркас SPA.
     * Кнопка отправки при этом кликалась и поле очищалось, но запрос не уходил
     * (draftLen=0, answers=0), а сервер лишь создавал пустой чат.
     */
    suspend fun awaitPageReady(web: WebView, timeoutMs: Long = 25_000L): Boolean {
        val startedAt = System.currentTimeMillis()
        var lastTextLen = -1
        var lastUrl = "?"
        while (System.currentTimeMillis() - startedAt < timeoutMs) {
            val st = readSubmitState(web)
            if (st != null) {
                lastTextLen = st.textLen
                lastUrl = st.url
                if (st.textLen > 500 && isInputReady(web)) {
                    diag("ready: textLen=" + st.textLen + " sendReady=" + st.sendReady + " url=" + st.url)
                    return true
                }
            }
            delay(300L)
        }
        diag("ready: ТАЙМАУТ textLen=" + lastTextLen + " url=" + lastUrl)
        return false
    }

    /** Сколько блоков ответа ассистента сейчас на странице. */
    suspend fun countAnswers(web: WebView): Int = readSubmitState(web)?.answers ?: 0

    /**
     * Отправляет текст и убеждается, что запрос действительно ушёл:
     * выросло число блоков ответа, появился индикатор генерации или
     * поле ввода очистилось. Без этой проверки форма могла молча
     * не отправиться, и приложение висело в ожидании до общего таймаута.
     */
    // 60 с: в логах 1.4.15 отказы упирались в 35 с при ещё не отрисованной
    // странице (textLen 61-62). Теперь ждём готовность страницы ДО клика,
    // поэтому бюджет увеличен: до 25 с на отрисовку + запас на отправку.
    suspend fun sendMessageChecked(web: WebView, text: String, timeoutMs: Long = 60_000L): SubmitReport {
        // Фаза 1: страница должна быть отрисована. Иначе клик уходит в пустой
        // каркас SPA, поле формально очищается, а запрос на сервер не уходит.
        val pageReady = awaitPageReady(web)
        if (!pageReady) diag("send: страница не готова (ready=false) — отправляем вслепую")
        if (text.isBlank()) return SubmitReport(false, "Пустой запрос")
        val before = countAnswers(web)
        if (!seedPrompt(web, text)) {
            return SubmitReport(false, "Поле ввода DeepSeek не найдено на странице")
        }
        delay(250L)
        // Пустой черновик после вставки = React не принял текст (поле пересоздалось
        // или страница не готова). Раньше это ошибочно считалось успешной отправкой,
        // и приложение висело в ожидании ответа до самого таймаута.
        val draftAfterSeed = readSubmitState(web)?.draftLen ?: 0
        Log.d(TAG, "sendMessageChecked: вставлено=" + text.length + ", черновик=" + draftAfterSeed)
        diag("send: вставлено=" + text.length + " черновик=" + draftAfterSeed + " answersBefore=" + before)
        if (draftAfterSeed <= 0) {
            return SubmitReport(false, "DeepSeek не принял текст в поле ввода — страница не готова")
        }
        val submitted = submitPrompt(web)
        diag("send: submit=" + submitted)
        // Разбираем код ДО ожидания: часть кодов означает, что нажимать было нечего.
        // Раньше любой клик давал "непустую строку" и превращался в общую отписку про VPN.
        if (submitted.isEmpty()) {
            return SubmitReport(false, "Кнопка отправки DeepSeek не найдена — страница не готова")
        }
        if (submitted == "no-input") {
            return SubmitReport(false, "Поле ввода DeepSeek не найдено на странице")
        }
        if (submitted == "disabled") {
            return SubmitReport(false, "Кнопка отправки DeepSeek заблокирована: текст не принят полем ввода")
        }
        val startedAt = System.currentTimeMillis()
        // Доказательства того, что запрос реально ушёл. В логах 1.4.16 ВСЕ отправки
        // завершались FAIL при фактически доставленном сообщении: пользователь видел
        // и свой запрос, и ответ на сайте, а приложение показывало ошибку — до
        // waitForAnswer дело не доходило, и чат работал «в одну сторону».
        // Причина: answers считает блоки [class*="ds-markdown"], а список сообщений
        // виртуализирован — старые блоки размонтируются, счётчик падает (14 -> 4),
        // роста не происходит никогда; busy по иконке Stop тоже не срабатывает.
        var sawDraftClear = false
        var draftClearAt = 0L
        val baseState = readSubmitState(web)
        val urlBefore = baseState?.url.orEmpty()
        val lastLenBefore = baseState?.lastLen ?: 0
        while (System.currentTimeMillis() - startedAt < timeoutMs) {
            delay(500L)
            val st = readSubmitState(web) ?: continue
            // 1. Появился новый блок ответа.
            if (st.answers > before) return SubmitReport(true)
            // 2. Виден индикатор генерации.
            if (st.busy) return SubmitReport(true)
            // 3. Текст последнего ответа изменился — идёт стриминг нового ответа.
            if (st.lastLen != lastLenBefore) return SubmitReport(true)
            if (st.draftLen == 0) {
                if (!sawDraftClear) {
                    sawDraftClear = true
                    draftClearAt = System.currentTimeMillis()
                }
                // 4. Поле очистилось и адрес сменился — сервер создал новый чат.
                if (urlBefore.isNotEmpty() && st.url != urlBefore) return SubmitReport(true)
            }
            // 5. Мягкий выход: поле очистилось после нажатия реальной кнопки отправки,
            //    но индикаторы молчат. Ответ дождётся waitForAnswer. Ложное «ok»
            //    стоит одного ожидания, ложный отказ блокирует уже пришедший ответ.
            if (sawDraftClear && System.currentTimeMillis() - draftClearAt > 8_000L) {
                diag("send: OK по очистке поля submit=" + submitted)
                return SubmitReport(true)
            }
        }
        diag("send: FAIL submit=" + submitted + " sawDraftClear=" + sawDraftClear + " answersBefore=" + before)
        diagState(web, "send-FAIL")
        val reason = when {
            submitted == "enter" && !sawDraftClear ->
                "Enter не отправил сообщение: поле ввода не очистилось. Откройте чат DeepSeek вручную и нажмите «Отправить»"
            sawDraftClear ->
                "Текст принят и поле очистилось, но ответ не начал генерироваться. Проверьте VPN и вход в аккаунт."
            else ->
                "Кнопка отправки нажата, но поле ввода не очистилось — DeepSeek не принял запрос. Проверьте VPN и вход в аккаунт."
        }
        return SubmitReport(false, reason)
    }

    /** Вставляет текст, отправляет и проверяет, что запрос действительно ушёл. */
    suspend fun sendMessage(web: WebView, text: String): Boolean = sendMessageChecked(web, text).ok

    /** Извлекает текст последнего ответа ассистента: три стратегии по очереди. */
    suspend fun readLastAnswer(web: WebView): String? {
        val raw = evalJs(web, EXTRACT_JS.trimIndent()) ?: return null
        return raw
            .removeSurrounding("\"")
            .replace("\\n", "\n")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .takeIf { it.isNotBlank() && it != "null" }
    }


    private data class WaitProbe(val text: String, val bodyLen: Int, val generating: Boolean)

    /** Единый опрос страницы в ожидании ответа (см. WAIT_PROBE_JS). */
    private suspend fun readWaitProbe(
        web: WebView,
        baseline: String,
        sentPrompt: String
    ): WaitProbe? {
        val script = WAIT_PROBE_JS.trimIndent()
            .replace("__BASE__", JSONObject.quote(baseline.take(400)))
            .replace("__SENT__", JSONObject.quote(sentPrompt.take(400)))
        val raw = evalJs(web, script, 12_000L) ?: return null
        val json = raw.removeSurrounding("\"")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
        return runCatching {
            val o = JSONObject(json)
            WaitProbe(
                text = o.optString("t"),
                bodyLen = o.optInt("len"),
                generating = o.optBoolean("gen")
            )
        }.getOrNull()
    }

    /**
     * Признак идущей генерации.
     *
     * ВАЖНО: прежняя версия отбрасывала элементы по getBoundingClientRect().
     * В фоновом хосте (offset -10000dp) геометрия вырождена, все размеры нулевые,
     * поэтому цикл не доходил ни до одной кнопки и busy не становился true НИКОГДА
     * (в логе 1.4.15 busy=false во всех четырёх запросах, включая успешный).
     * Теперь проверка только по DOM: квадратная иконка Stop (svg с rect и без path).
     */
    private val GENERATING_JS = """
        (function(){
          const nodes = Array.from(document.querySelectorAll('div[role="button"], button'));
          for (const n of nodes) {
            const l = (n.getAttribute('aria-label') || '').toLowerCase();
            const c = (n.className || '').toString().toLowerCase();
            if (l.indexOf('stop') >= 0 || l.indexOf('останов') >= 0) return true;
            if (c.indexOf('stop') >= 0) return true;
            const svg = n.querySelector('svg');
            if (!svg) continue;
            if (svg.querySelector('rect') && !svg.querySelector('path')) return true;
          }
          return false;
        })()
    """

    /**
     * Ждёт завершения ответа веб-чата. Приоритет — точный сигнал (исчезновение Stop);
     * резерв — стабилизация текста ответа в течение [STABLE_MS]. Если и это не сработало,
     * срабатывает жёсткий таймаут, и вызывающая сторона показывает ошибку.
     */
    suspend fun waitForAnswer(
        web: WebView,
        previousText: String?,
        timeoutMs: Long = TIMEOUT_MS,
        onProgress: (String) -> Unit = {},
        sentPrompt: String = ""
    ): String? {
        val baseline = previousText.orEmpty()
        diag("wait: старт baselineLen=" + baseline.length)
        val startedAt = System.currentTimeMillis()
        var lastText = ""
        var lastChangeAt = System.currentTimeMillis()
        var sawAnyText = false
        var polls = 0

        var baseBodyLen = 0
        var grewAt = 0L

        while (System.currentTimeMillis() - startedAt < timeoutMs) {
            delay(POLL_INTERVAL_MS)
            // Один запрос к странице вместо двух: и текст, и длина body, и генерация.
            val probe = readWaitProbe(web, baseline, sentPrompt)
            val current = probe?.text.orEmpty()
            if (probe != null && baseBodyLen <= 0) baseBodyLen = probe.bodyLen
            val changed = current != lastText
            if (changed) {
                lastText = current
                lastChangeAt = System.currentTimeMillis()
                if (current.isNotBlank() && current != baseline) {
                    sawAnyText = true
                    onProgress(current)
                }
            }
            // Запасной сигнал: страница заметно выросла — на ней появился текст ответа,
            // даже если селекторы блоков не совпали с разметкой.
            if (probe != null && baseBodyLen > 0 && probe.bodyLen - baseBodyLen > 120) {
                if (grewAt == 0L) grewAt = System.currentTimeMillis()
            } else {
                grewAt = 0L
            }
            val generating = probe?.generating ?: false
            polls++
            if (polls % 10 == 0) diag(
                "wait: polls=" + polls + " len=" + current.length +
                    " bodyLen=" + (probe?.bodyLen ?: -1) +
                    " gen=" + generating + " sawAny=" + sawAnyText
            )
            val stableFor = System.currentTimeMillis() - lastChangeAt
            val grewFor = if (grewAt > 0L) System.currentTimeMillis() - grewAt else -1L
            // Текст вырос по body, но блоки не распознаны: считаем, что ответ виден.
            if (!sawAnyText && grewFor >= STABLE_MS && current.isNotBlank()) {
                sawAnyText = true
                lastChangeAt = System.currentTimeMillis()
                onProgress(current)
            }
            // Готово, если текст отличается от исходного и стабилен достаточно долго
            if (sawAnyText && stableFor >= STABLE_MS) {
                // при явном индикаторе генерации ждём ещё, но не дольше остатка таймаута
                if (generating) continue
                diag("wait: готово по стабильности len=" + lastText.length)
                return lastText
            }
            // Резервный выход: текст не менялся дольше жёсткого порога.
            // ВАЖНО: не зависит от индикатора генерации. Кнопка Stop могла «залипнуть».
            if (sawAnyText && stableFor >= HARD_STABLE_MS) {
                diag("wait: выход по стабильности (gen=" + generating + ") len=" + lastText.length)
                return lastText
            }
        }
        val tail = lastText.takeIf { it.isNotBlank() && it != baseline }
        diag("wait: ТАЙМАУТ len=" + lastText.length + " sawAny=" + sawAnyText)
        diagState(web, "wait-TIMEOUT")
        Log.w(TAG, "waitForAnswer: таймаут " + timeoutMs + " мс, получено " + (tail?.length ?: 0) + " символов, видели текст: " + sawAnyText)
        return tail
    }

    /** Разрешённые пользователем инструменты (имена из AgentTools). */
    class ToolPolicy(
        val enabledTools: Set<String>,
        val maxIterations: Int = 8,
        val maxCalls: Int = 20,
        val enableSkills: Boolean = false,
        val executionMode: AgentExecutionMode = AgentExecutionMode.BUILD
    )

    /** Итог одного прогона tool-loop. */
    data class ToolLoopOutcome(
        val finalText: String,
        val iterations: Int,
        val calls: Int,
        val failed: Boolean = false,
        val failReason: String? = null
    )

    /**
     * Основной цикл: отправляет промпт, ждёт ответ, извлекает вызовы инструментов,
     * выполняет разрешённые и возвращает результат обратно в чат следующим сообщением.
     *
     * @param systemPrefix добавляется к первому сообщению (промпт агента / скиллы).
     */
    suspend fun runToolLoop(
        web: WebView,
        userPrompt: String,
        policy: ToolPolicy,
        systemPrefix: String = "",
        isCancelled: () -> Boolean = { false },
        onStatus: (String) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ): ToolLoopOutcome {
        var callsUsed = 0
        var lastAnswer: String? = runCatching { readLastAnswer(web) }.getOrNull()
        var finalText = ""
        var parseRetryUsed = false

        val firstMessage = if (policy.executionMode == AgentExecutionMode.PLAN) {
            // Do not forward a BUILD agent/skill prefix into a PLAN request.
            "РЕЖИМ ПЛАНА: не вызывай инструменты и не выполняй действия. " +
                "Дай пошаговый план с рисками и ожидаемыми результатами.\n\n" + userPrompt
        } else if (systemPrefix.isBlank()) {
            userPrompt
        } else {
            systemPrefix.trimEnd() + "\n\n" + userPrompt
        }

        val firstReport = sendMessageChecked(web, firstMessage)
        if (!firstReport.ok) {
            return ToolLoopOutcome(
                finalText = "",
                iterations = 0,
                calls = 0,
                failed = true,
                failReason = firstReport.reason
            )
        }

        var iteration = 0
        while (iteration < policy.maxIterations) {
            if (isCancelled()) break
            iteration++
            onStatus("Ожидание ответа DeepSeek (итерация $iteration)...")

            val answer = waitForAnswer(web, lastAnswer, onProgress = onPartial)
            if (answer.isNullOrBlank()) {
                return ToolLoopOutcome(
                    finalText = finalText,
                    iterations = iteration,
                    calls = callsUsed,
                    failed = true,
                    failReason = "Ответ не получен: кнопка Stop не исчезла и текст не стабилизировался за $TIMEOUT_MS мс"
                )
            }
            lastAnswer = answer

            // PLAN is a hard policy boundary for the separate WebView loop too:
            // never parse, retry, or execute a tool call in this mode.
            if (policy.executionMode == AgentExecutionMode.PLAN) {
                val planText = AgentTools.stripToolCallBlocks(answer).trim().ifEmpty { answer.trim() }
                return ToolLoopOutcome(planText, iteration, callsUsed)
            }

            // Строгий текстовый протокол (Этап 2): один ретрай при ошибке парсинга.
            val parsed = TextToolProtocol.parse(answer, allowedTools = policy.enabledTools)
            if (parsed is TextToolProtocol.TextToolParseResult.Malformed && !parseRetryUsed) {
                parseRetryUsed = true
                onStatus("Агент исправляет формат команды...")
                val retryReport = sendMessageChecked(web, TextToolProtocol.retryPrompt(parsed.reason))
                if (!retryReport.ok) {
                    return ToolLoopOutcome(
                        finalText = finalText,
                        iterations = iteration,
                        calls = callsUsed,
                        failed = true,
                        failReason = retryReport.reason
                    )
                }
                continue
            }
            val allowed = (parsed as? TextToolProtocol.TextToolParseResult.Success)
                ?.calls?.filter { it.tool in policy.enabledTools }.orEmpty()

            if (allowed.isEmpty()) {
                // нет вызовов — это финальный ответ
                finalText = AgentTools.stripToolCallBlocks(answer).trim().ifEmpty { answer.trim() }
                return ToolLoopOutcome(finalText, iteration, callsUsed)
            }

            // бюджет вызовов
            val budgetLeft = policy.maxCalls - callsUsed
            if (budgetLeft <= 0) {
                finalText = AgentTools.stripToolCallBlocks(answer).trim()
                return ToolLoopOutcome(
                    finalText,
                    iteration,
                    callsUsed,
                    failed = true,
                    failReason = "Исчерпан лимит вызовов инструментов (${policy.maxCalls})"
                )
            }

            val batch = allowed.take(budgetLeft)
            val observations = StringBuilder()
            for (call in batch) {
                if (isCancelled()) break
                callsUsed++
                onStatus("⚙️ Выполняется: ${call.tool}...")
                val res = runCatching { AgentTools.execute(appContext, call) }.getOrNull()
                val ok = res?.ok == true
                observations.append("<tool_result tool=\"${call.tool}\" status=\"").append(if (ok) "ok" else "error").append("\">\n")
                observations.append(
                    ContextBuilder.truncateText(
                        res?.output ?: "Ошибка выполнения инструмента",
                        MAX_OBSERVATION_CHARS
                    )
                )
                observations.append("\n</tool_result>\n")
            }

            if (isCancelled()) break

            val followUp = "Результаты инструментов:\n" + observations.toString() +
                "\nПродолжай: если задача решена — дай итоговый ответ пользователю без вызовов инструментов."

            val followReport = sendMessageChecked(web, followUp)
            if (!followReport.ok) {
                return ToolLoopOutcome(
                    finalText = finalText,
                    iterations = iteration,
                    calls = callsUsed,
                    failed = true,
                    failReason = followReport.reason
                )
            }
        }

        // лимит итераций
        val tail = AgentTools.stripToolCallBlocks(lastAnswer.orEmpty()).trim()
        return ToolLoopOutcome(
            finalText = tail,
            iterations = iteration,
            calls = callsUsed,
            failed = true,
            failReason = "Достигнут лимит итераций (${policy.maxIterations})"
        )
    }
}
