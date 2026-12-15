const byId = id => document.getElementById(id);
const form = byId("chat-form");
const question = byId("question");
const status = byId("status");
const messages = byId("messages");
const suggestions = byId("suggestions");
let conversationId = sessionStorage.getItem("policy-conversation");
let busy = false;

function rememberConversation(id) {
  conversationId = id;
  if (id) sessionStorage.setItem("policy-conversation", id);
  else sessionStorage.removeItem("policy-conversation");
  byId("clear").disabled = busy || !id;
}

function setBusy(value) {
  busy = value;
  for (const control of [byId("new-chat"), byId("send"), question]) control.disabled = value;
  byId("clear").disabled = value || !conversationId;
}

async function request(path, options) {
  const response = await fetch(path, options);
  if (response.status === 204) return null;
  const body = await response.json();
  if (!response.ok) {
    const error = new Error(body.message || "The request could not be completed.");
    error.code = body.code;
    throw error;
  }
  return body;
}

function append(text, kind, detail) {
  const card = document.createElement("article");
  card.classList.add("message", kind);
  const label = document.createElement("strong");
  label.textContent = kind === "question" ? "You" : "Policy Desk";
  const paragraph = document.createElement("p");
  paragraph.textContent = text;
  card.append(label, paragraph);
  if (detail) {
    const meta = document.createElement("div");
    meta.classList.add("meta");
    meta.textContent = detail;
    card.append(meta);
  }
  messages.append(card);
  suggestions.hidden = true;
}

function clearView() {
  rememberConversation(null);
  messages.replaceChildren();
  suggestions.hidden = false;
}

const format = new Intl.NumberFormat();
function cost(amount, currency) {
  return new Intl.NumberFormat(undefined, { style: "currency", currency, maximumFractionDigits: 6 }).format(amount);
}

async function refreshUsage() {
  try {
    const usage = await request("/api/usage");
    for (const name of ["requests", "inputTokens", "contextTokens", "historyTokens", "outputTokens"]) {
      byId(name).textContent = format.format(usage[name]);
    }
    byId("estimatedCost").textContent = cost(usage.estimatedCost, usage.currency);
  } catch {
    byId("estimatedCost").textContent = "Unavailable";
  }
}

question.addEventListener("keydown", event => {
  if (event.key !== "Enter" || event.shiftKey || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  if (!event.repeat && !busy && question.value.trim()) form.requestSubmit();
});

form.addEventListener("submit", async event => {
  event.preventDefault();
  const message = question.value.trim();
  if (!message || busy) return;
  setBusy(true);
  status.textContent = "Checking the policies…";
  try {
    const result = await request("/api/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ conversationId, message })
    });
    rememberConversation(result.conversationId);
    append(message, "question");
    const details = result.sources.length ? [result.sources.join(", ")] : [];
    if (result.usage.totalTokens) {
      details.push(format.format(result.usage.totalTokens) + " tokens");
      details.push(cost(result.usage.estimatedCost, result.usage.currency) + " estimated");
    }
    append(result.answer, "answer", details.join(" · "));
    question.value = "";
    status.textContent = "";
  } catch (error) {
    if (error.code === "conversation_not_found") clearView();
    status.textContent = error.message;
  } finally {
    setBusy(false);
    question.focus();
    await refreshUsage();
  }
});

suggestions.addEventListener("click", event => {
  if (event.target.tagName !== "BUTTON" || busy) return;
  question.value = event.target.textContent;
  form.requestSubmit();
});

byId("new-chat").addEventListener("click", () => {
  clearView();
  question.value = "";
  status.textContent = "";
  question.focus();
});

byId("clear").addEventListener("click", async () => {
  if (!conversationId) return;
  setBusy(true);
  try {
    await request("/api/conversations/" + conversationId, { method: "DELETE" });
    clearView();
    status.textContent = "Conversation cleared.";
  } catch (error) {
    if (error.code === "conversation_not_found") clearView();
    status.textContent = error.message;
  } finally {
    setBusy(false);
    question.focus();
  }
});

async function restore() {
  if (!conversationId) return;
  setBusy(true);
  try {
    const history = await request("/api/conversations/" + conversationId);
    for (const turn of history.turns) {
      append(turn.question, "question");
      append(turn.answer, "answer", turn.sources.join(", "));
    }
  } catch (error) {
    if (error.code === "conversation_not_found") clearView();
    else status.textContent = "Previous conversation could not be loaded.";
  } finally {
    setBusy(false);
  }
}

restore();
refreshUsage();
