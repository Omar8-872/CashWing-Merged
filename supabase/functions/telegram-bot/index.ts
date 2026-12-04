// CashWing Telegram bot (Supabase Edge Function, Deno).
// Secrets (Dashboard -> Edge Functions -> Secrets):
//   TELEGRAM_BOT_TOKEN       from @BotFather
//   TELEGRAM_WEBHOOK_SECRET  a long random string you invent (also given to setWebhook)
// SUPABASE_URL and SUPABASE_SERVICE_ROLE_KEY are provided to Edge Functions automatically.
// Deploy with JWT verification OFF (Telegram does not send a Supabase JWT):
//   supabase functions deploy telegram-bot --no-verify-jwt

const BOT_TOKEN = Deno.env.get("TELEGRAM_BOT_TOKEN") ?? "";
const WEBHOOK_SECRET = Deno.env.get("TELEGRAM_WEBHOOK_SECRET") ?? "";
const SB_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SB_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";

// ---------- texts (Arabic when the user's Telegram is Arabic, English otherwise) ----------
const T = {
  ar: {
    open_from_app: "افتح البوت من داخل تطبيق CashWing عشان نبدأ.",
    share_phone: "عشان نتأكد إن الرقم رقمك، اضغط الزرار اللي تحت وشارك رقمك.",
    share_btn: "مشاركة رقمي",
    pick: (label: string, signup: boolean) =>
      `${signup ? "طلب إنشاء حساب CashWing" : "طلب دخول CashWing"}` +
      `${label ? ` من جهاز: ${label}` : ""}.\n\n` +
      "اختار الرقم اللي ظاهر دلوقتي على شاشة التطبيق.\n" +
      "لو الطلب مش منك اضغط «مش أنا».",
    not_me: "مش أنا 🚫",
    approved: "تمام ✅ ارجع لتطبيق CashWing.",
    denied: "اتلغى الطلب 🚫 ابدأ من التطبيق لو عايز تحاول تاني.",
    invalid: "الطلب انتهى أو مش صالح. ابدأ من التطبيق من جديد.",
    other_account: "الرقم ده مربوط بحساب تيليجرام تاني. اتواصل مع الدعم.",
    tg_used: "حساب تيليجرام ده مربوط برقم تاني.",
    mismatch: "الرقم اللي شاركته مش نفس الرقم اللي كتبته في التطبيق. اتلغى الطلب.",
    not_own: "لازم تشارك رقمك أنت بالزرار، مش جهة اتصال تانية.",
    no_request: "مفيش طلب شغال. ابدأ من التطبيق.",
    error: "حصلت مشكلة. جرّب تاني بعد شوية.",
  },
  en: {
    open_from_app: "Open this bot from inside the CashWing app to begin.",
    share_phone: "To confirm the number is yours, tap the button below and share your phone number.",
    share_btn: "Share my number",
    pick: (label: string, signup: boolean) =>
      `${signup ? "CashWing sign-up request" : "CashWing login request"}` +
      `${label ? ` from device: ${label}` : ""}.\n\n` +
      "Tap the number that is shown on the app screen right now.\n" +
      "If this was not you, tap “Not me”.",
    not_me: "Not me 🚫",
    approved: "Done ✅ Go back to the CashWing app.",
    denied: "Request cancelled 🚫 Start again from the app if you want to retry.",
    invalid: "This request expired or is not valid. Start again from the app.",
    other_account: "This number is linked to a different Telegram account. Contact support.",
    tg_used: "This Telegram account is linked to a different number.",
    mismatch: "The number you shared is not the number typed in the app. Request cancelled.",
    not_own: "Please share your own number with the button, not another contact.",
    no_request: "No active request. Start from the app.",
    error: "Something went wrong. Try again in a moment.",
  },
};
type Lang = typeof T.ar;
const tr = (code?: string): Lang => ((code ?? "").toLowerCase().startsWith("ar") ? T.ar : (T.en as unknown as Lang));

// ---------- Telegram + Supabase calls ----------
async function tg(method: string, body: Record<string, unknown>) {
  const res = await fetch(`https://api.telegram.org/bot${BOT_TOKEN}/${method}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) console.error("telegram", method, res.status, await res.text());
}

async function rpc(fn: string, args: Record<string, unknown>): Promise<Record<string, unknown>> {
  const res = await fetch(`${SB_URL}/rest/v1/rpc/${fn}`, {
    method: "POST",
    headers: { apikey: SB_KEY, Authorization: `Bearer ${SB_KEY}`, "Content-Type": "application/json" },
    body: JSON.stringify(args),
  });
  if (!res.ok) {
    console.error("rpc", fn, res.status, await res.text());
    return { error: "SERVER" };
  }
  return await res.json();
}

function pickKeyboard(l: Lang, challengeId: string, options: number[]) {
  return {
    inline_keyboard: [
      options.map((n) => ({ text: String(n), callback_data: `p:${challengeId}:${n}` })),
      [{ text: l.not_me, callback_data: `n:${challengeId}` }],
    ],
  };
}

function errorText(l: Lang, code: unknown): string {
  switch (code) {
    case "OTHER_ACCOUNT": return l.other_account;
    case "TG_USED": return l.tg_used;
    case "PHONE_MISMATCH": return l.mismatch;
    case "NOT_OWN_CONTACT": return l.not_own;
    case "NO_REQUEST": return l.no_request;
    case "INVALID": return l.invalid;
    default: return l.error;
  }
}

// ---------- update handlers ----------
// deno-lint-ignore no-explicit-any
async function onMessage(msg: any) {
  if (msg?.chat?.type !== "private" || !msg.from?.id) return; // private chats only
  const l = tr(msg.from.language_code);
  const chatId = msg.chat.id;
  const fromId: number = msg.from.id;

  // 1) the contact the user shared with the button
  if (msg.contact) {
    const r = await rpc("tg_bot_contact", {
      p_tg_id: fromId,
      p_contact_user_id: msg.contact.user_id ?? null, // missing for a typed-in contact card: the server refuses it
      p_phone: String(msg.contact.phone_number ?? ""),
    });
    await tg("sendMessage", { chat_id: chatId, text: "…", reply_markup: { remove_keyboard: true } });
    if (r.state === "PICK") {
      await tg("sendMessage", {
        chat_id: chatId,
        text: l.pick(String(r.device_label ?? ""), r.purpose === "SIGNUP"),
        reply_markup: pickKeyboard(l, String(r.challenge_id), r.options as number[]),
      });
    } else {
      await tg("sendMessage", { chat_id: chatId, text: errorText(l, r.error) });
    }
    return;
  }

  // 2) /start <code> (the t.me link from the app)
  const m = typeof msg.text === "string" ? msg.text.match(/^\/start(?:\s+([0-9a-f]{48}))?$/) : null;
  if (!m) return;
  if (!m[1]) {
    await tg("sendMessage", { chat_id: chatId, text: l.open_from_app });
    return;
  }
  const r = await rpc("tg_bot_start", { p_nonce: m[1], p_tg_id: fromId });
  if (r.state === "CONTACT") {
    await tg("sendMessage", {
      chat_id: chatId,
      text: l.share_phone,
      reply_markup: {
        keyboard: [[{ text: l.share_btn, request_contact: true }]],
        resize_keyboard: true,
        one_time_keyboard: true,
      },
    });
  } else if (r.state === "PICK") {
    await tg("sendMessage", {
      chat_id: chatId,
      text: l.pick(String(r.device_label ?? ""), r.purpose === "SIGNUP"),
      reply_markup: pickKeyboard(l, String(r.challenge_id), r.options as number[]),
    });
  } else {
    await tg("sendMessage", { chat_id: chatId, text: errorText(l, r.error) });
  }
}

// deno-lint-ignore no-explicit-any
async function onCallback(cb: any) {
  const l = tr(cb.from?.language_code);
  const chatId = cb.message?.chat?.id;
  const messageId = cb.message?.message_id;
  const data = String(cb.data ?? "");
  const fromId: number = cb.from?.id;
  let text = l.invalid;

  const pick = data.match(/^p:([0-9a-f-]{36}):(\d{2})$/);
  const no = data.match(/^n:([0-9a-f-]{36})$/);
  if (pick && fromId) {
    const r = await rpc("tg_bot_pick", { p_id: pick[1], p_tg_id: fromId, p_pick: Number(pick[2]) });
    text = r.result === "APPROVED" ? l.approved : r.result === "DENIED" ? l.denied : l.invalid;
  } else if (no && fromId) {
    const r = await rpc("tg_bot_deny", { p_id: no[1], p_tg_id: fromId });
    text = r.result === "DENIED" ? l.denied : l.invalid;
  }
  await tg("answerCallbackQuery", { callback_query_id: cb.id });
  if (chatId && messageId) {
    // replace the buttons with the result so the same request cannot be tapped again
    await tg("editMessageText", { chat_id: chatId, message_id: messageId, text });
  }
}

Deno.serve(async (req) => {
  if (req.method !== "POST") return new Response("ok");
  // only Telegram knows this secret (it is set with setWebhook)
  if (!WEBHOOK_SECRET || req.headers.get("x-telegram-bot-api-secret-token") !== WEBHOOK_SECRET) {
    return new Response("forbidden", { status: 403 });
  }
  try {
    const update = await req.json();
    if (update.message) await onMessage(update.message);
    else if (update.callback_query) await onCallback(update.callback_query);
  } catch (e) {
    console.error("update failed", e); // still answer 200 so Telegram does not retry the same update forever
  }
  return new Response("ok");
});
