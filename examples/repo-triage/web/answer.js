const drafts = new Map();

export function clearAnswers() { drafts.clear(); }

function node(tag, className, text) {
  const element = document.createElement(tag);
  element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}

export function renderAnswer(event, submit) {
  if (event.merged) return null;
  const question = event.blocking_question;
  if (!question) {
    const code = event.diagnostic?.code;
    if (!code || code === "OK") return null;
    const section = node("section", "block");
    section.append(node("h3", "", "队列诊断"));
    const messages = {
      SOURCE_FETCH_FAILED: "源码版本拉取失败，调度器将按退避策略重试。",
      SOURCE_FETCH_TIMEOUT: "源码版本拉取超时，调度器将稍后重试。",
      SOURCE_CACHE_BUSY: "源码镜像正在更新，请稍后刷新。",
      REMOTE_TRANSPORT_FAILED: "上游连接失败，调度器将稍后重试。",
    };
    section.append(node("p", "", messages[code] || "该输入尚未完成处理，请根据诊断码检查。"));
    section.append(node("p", "subtle", code));
    return section;
  }
  let draft = drafts.get(question.attention_id);
  if (!draft) {
    draft = { key: crypto.randomUUID(), text: "", pending: false, error: "" };
    drafts.set(question.attention_id, draft);
  }
  const section = node("section", "block");
  section.append(node("h3", "", "需要人工补充"));
  section.append(node("p", "summary", question.question));
  const input = node("textarea", "answer-input");
  input.setAttribute("aria-label", "人工补充回答");
  input.placeholder = "填写你确认的事实或决策，不确定的内容请明确说明";
  input.maxLength = 700;
  input.value = draft.text;
  input.disabled = draft.pending;
  input.oninput = () => { draft.text = input.value; };
  const button = node("button", "", "提交回答并续办");
  button.disabled = draft.pending;
  const message = node("p", "usage-note", draft.error);
  message.setAttribute("role", "status");
  button.onclick = async () => {
    if (draft.pending) return;
    if (!draft.text.trim()) {
      message.textContent = "请先填写回答。";
      return;
    }
    draft.pending = true;
    button.disabled = input.disabled = true;
    try {
      await submit({ text: draft.text, key: draft.key, attention_id: question.attention_id });
      drafts.delete(question.attention_id);
    } catch (error) {
      draft.error = error.message + " 回答已保留，未自动重复提交。";
      message.textContent = draft.error;
    } finally {
      draft.pending = false;
      button.disabled = input.disabled = false;
    }
  };
  section.append(input, button, message, node("p", "usage-note", "最多700字符。只提交你的回答，不自动代答；随后由调度器续办。"));
  return section;
}
