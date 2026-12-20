import { useEffect, useRef, useState, FormEvent } from "react";
import { createRoot } from "react-dom/client";
import {
  ArrowRight,
  Check,
  ChevronDown,
  CircleCheck,
  Clock3,
  Copy,
  FileCheck2,
  Files,
  FileText,
  Plus,
  Search,
  X,
  ChartNoAxesColumn,
  Layers3,
} from "lucide-react";
import "@fontsource-variable/manrope";
import "./style.css";

type User = { id: string; name: string; operator: boolean };
type Task = {
  id: string;
  title: string;
  status: string;
  created_at: string;
  issued_at: string;
  document_number: number;
  content?: string;
  failures: number;
  discrepancy: boolean;
  next_at?: string;
  events?: {
    kind: string;
    at: string;
    correlation_id?: string;
    actor: string;
  }[];
};
const people = {
  anna: "Анна Волкова",
  ivan: "Иван Орлов",
  operator: "Олег Соколов",
};
const day = new Date().toISOString().slice(0, 10);
const date = (value: string) =>
  new Date(value).toLocaleString("ru-RU", {
    timeZone: "UTC",
    day: "2-digit",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  });
async function api(url: string, options: RequestInit = {}) {
  const res = await fetch("/api/" + url, {
    ...options,
    headers: { "X-Hub": "1", ...options.headers },
  });
  if (!res.ok) throw new Error(String(res.status));
  return res.json();
}

function App() {
  const [user, setUser] = useState<User>();
  const [failed, setFailed] = useState(false);
  const [menu, setMenu] = useState(false);
  async function login(id?: string) {
    setFailed(false);
    setMenu(false);
    setUser(undefined);
    try {
      const data = id
        ? await api("demo/" + id, { method: "POST" })
        : await api("me");
      setUser(data);
    } catch (error) {
      if (!id && String(error) === "Error: 401") return login("anna");
      setFailed(true);
    }
  }
  useEffect(() => {
    void login();
  }, []);
  if (!user)
    return (
      <main>
        {failed ? (
          <button onClick={() => login()}>Подключиться повторно</button>
        ) : (
          "Загрузка…"
        )}
      </main>
    );
  return (
    <Workspace
      key={user.id}
      user={user}
      account={
        <div className="account">
          <button
            className="identity"
            aria-expanded={menu}
            onClick={() => setMenu(!menu)}
          >
            <b>
              {user.name
                .split(" ")
                .map((s) => s[0])
                .join("")}
            </b>
            <span>
              {user.name}
              <small>{user.operator ? "Оператор" : "Инициатор"}</small>
            </span>
            <ChevronDown size={16} />
          </button>
          {menu && (
            <div className="menu">
              <small>Демо-пользователи</small>
              {Object.entries(people).map(([id, name]) => (
                <button key={id} onClick={() => login(id)}>
                  {name} {user.id === id && <Check size={16} />}
                </button>
              ))}
            </div>
          )}
        </div>
      }
    />
  );
}
function Workspace({
  user,
  account,
}: {
  user: User;
  account: React.ReactNode;
}) {
  const [report, setReport] = useState(false);
  const [from, setFrom] = useState(day.slice(0, 8) + "01");
  const [to, setTo] = useState(day);
  const [query, setQuery] = useState("");
  const [rows, setRows] = useState<Task[]>([]);
  const [selected, select] = useState("");
  const [task, setTask] = useState<Task>();
  const [error, setError] = useState("");
  const [copied, setCopied] = useState(false);
  const draftKey = "submission-" + user.id;
  const draft = JSON.parse(localStorage.getItem(draftKey) || "null");
  const [open, setOpen] = useState(!!draft);
  const [rev, refresh] = useState(0);
  const [ready, setReady] = useState(false);
  const path = report ? "report?from=" + from + "&to=" + to : "tasks";
  const filter = (t: Task) =>
    (t.title + " " + (t.document_number || ""))
      .toLowerCase()
      .includes(query.trim().toLowerCase());
  useEffect(() => {
    let live = true;
    let timer: number;
    async function read() {
      if (report && (!from || !to || from > to)) {
        setRows([]);
        setTask(undefined);
        setError("Проверьте границы периода");
        return;
      }
      let list: Task[] = [];
      try {
        list = await api(path);
        const matches = list.filter(filter);
        const id = matches.find((t) => t.id === selected)?.id || matches[0]?.id;
        const current = id ? await api("tasks/" + id) : undefined;
        if (!live) return;
        setRows(list);
        setTask(current);
        setReady(true);
        setError("");
      } catch (e) {
        if (!live) return;
        setError(
          String(e) === "Error: 401"
            ? "Сессия истекла. Обновите страницу."
            : "Нет связи с приложением. Повторяем подключение…",
        );
      }
      if (live)
        timer = window.setTimeout(
          read,
          list?.some((t) => !t.document_number) ? 900 : 5000,
        );
    }
    void read();
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [path, selected, rev, query]);
  function switchTab(value: boolean) {
    if (report === value) return;
    setReport(value);
    select("");
    setQuery("");
    setRows([]);
    setTask(undefined);
    setReady(false);
  }
  const visible = rows.filter(filter);
  return (
    <>
      <header>
        <div className="bar">
          <div className="brand">
            <i>
              <Layers3 size={24} />
            </i>
            Реестр
          </div>
          <nav>
            <button
              className={!report ? "on" : ""}
              onClick={() => switchTab(false)}
            >
              <Files />
              Задания
            </button>
            <button
              className={report ? "on" : ""}
              onClick={() => switchTab(true)}
            >
              <ChartNoAxesColumn />
              Отчёт
            </button>
          </nav>
          {account}
        </div>
      </header>
      <main>
        <div className="intro">
          <div>
            <h1>
              {report
                ? "Отчёт о выпуске"
                : user.operator
                  ? "Все задания"
                  : "Мои задания"}
            </h1>
            <p>
              {report
                ? "По дате фактического выпуска · UTC"
                : "Выпуск документов и отслеживание результатов"}
            </p>
          </div>
          {!user.operator && !report && (
            <button className="primary" onClick={() => setOpen(true)}>
              <Plus />
              Новое задание
            </button>
          )}
        </div>
        {error && <p role="alert">{error}</p>}
        {report && (
          <section className="period">
            <label>
              С
              <input
                type="date"
                value={from}
                onChange={(e) => setFrom(e.target.value)}
              />
            </label>
            <label>
              По
              <input
                type="date"
                value={to}
                onChange={(e) => setTo(e.target.value)}
              />
            </label>
            <strong>Выпущено за период · {error ? "—" : rows.length}</strong>
          </section>
        )}
        <div className="grid">
          <section>
            <div className="search">
              <Search />
              <input
                aria-label="Поиск"
                placeholder="Поиск по названию или номеру"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
            </div>
            <div className="head row">
              <span>Документ</span>
              <span>{report ? "Выпущен" : "Создано"}, UTC</span>
              <span>Статус</span>
            </div>
            {visible.map((t) => (
              <button
                key={t.id}
                className={"row " + (task?.id === t.id ? "active" : "")}
                onClick={() => {
                  select(t.id);
                  setCopied(false);
                }}
              >
                <div className="doc">
                  <i>
                    <FileText />
                  </i>
                  <div>
                    <strong>{t.title}</strong>
                    <small>
                      {t.document_number
                        ? "№ " + t.document_number
                        : "Ожидает номера"}
                    </small>
                  </div>
                </div>
                <time>{date(report ? t.issued_at : t.created_at)}</time>
                <span className={t.document_number ? "pill success" : "pill"}>
                  {t.document_number ? <CircleCheck /> : <Clock3 />}
                  {t.document_number ? "Выполнено" : "В работе"}
                </span>
              </button>
            ))}
            {!visible.length && (
              <div className="empty">
                <Files size={36} />
                <h3>
                  {!ready
                    ? "Загрузка…"
                    : query
                      ? "Ничего не найдено"
                      : report
                        ? "Нет выпусков за период"
                        : "Заданий пока нет"}
                </h3>
                {ready && !report && !query && !user.operator && (
                  <p>Создайте задание для выпуска первого документа.</p>
                )}
              </div>
            )}
          </section>
          <section className="details">
            <h2>Карточка задания</h2>
            {task ? (
              <div className="body">
                <div
                  className={"result " + (task.document_number ? "issued" : "")}
                  aria-live="polite"
                >
                  {task.document_number ? (
                    <FileCheck2 size={30} />
                  ) : (
                    <Clock3 size={28} />
                  )}
                  <div>
                    <small>
                      {task.document_number
                        ? "Документ выпущен"
                        : task.status === "ACCEPTED"
                          ? "Принято сервисом"
                          : "Задание сохранено"}
                    </small>
                    <strong>
                      {task.document_number
                        ? "№ " + task.document_number
                        : "Ожидаем выпуск"}
                    </strong>
                  </div>
                </div>
                <h3>{task.title}</h3>
                {task.content && <p className="content">{task.content}</p>}
                {!task.document_number && (
                  <p>Повторно отправлять задание не нужно.</p>
                )}
                <dl>
                  <dt>Создано</dt>
                  <dd>{date(task.created_at)} UTC</dd>
                  <dt>Выпущено</dt>
                  <dd>
                    {task.issued_at ? date(task.issued_at) + " UTC" : "—"}
                  </dd>
                  <dt>ID операции</dt>
                  <dd>
                    <button
                      title={task.id}
                      onClick={async () => {
                        await navigator.clipboard.writeText(task.id);
                        setCopied(true);
                        setTimeout(() => setCopied(false), 1500);
                      }}
                    >
                      {copied ? "Скопировано" : task.id.slice(0, 8) + "…"}{" "}
                      <Copy />
                    </button>
                  </dd>
                </dl>
                {task.discrepancy && (
                  <p role="alert">
                    Сведения расходятся. Выполняется сверка с реестром.
                  </p>
                )}
                {user.operator && (
                  <ExchangeInfo
                    key={task.id}
                    task={task}
                    refresh={() => refresh((n) => n + 1)}
                  />
                )}
                <a
                  href={"http://127.0.0.1:18081/registry?id=" + task.id}
                  target="_blank"
                  rel="noreferrer"
                >
                  Проверить в эмуляторе <ArrowRight />
                </a>
              </div>
            ) : (
              <div className="empty">
                <FileText size={36} />
                <p>Здесь появятся данные задания</p>
              </div>
            )}
          </section>
        </div>
        {report && (
          <p className="note">
            Поздние подтверждения могут изменить итог за прошлые периоды.
          </p>
        )}
      </main>
      {open && (
        <Create
          storage={draftKey}
          close={() => setOpen(false)}
          done={(id) => {
            setOpen(false);
            select(id);
            setQuery("");
            refresh(rev + 1);
          }}
        />
      )}
    </>
  );
}

const eventLabels: Record<string, string> = {
  CREATED: "Задание сохранено",
  SEND: "Отправка поручения",
  CHECK: "Запрос состояния",
  SEND_APPLIED: "Ответ сервиса принят",
  CHECK_APPLIED: "Состояние получено при сверке",
  CALLBACK_APPLIED: "Получен результат выпуска",
  CALLBACK_IGNORED: "Повтор результата без изменений",
  CALLBACK_STALE: "Устаревшее событие пропущено",
  CHECK_IGNORED: "Изменений нет",
  EXPIRED: "Срок попытки истёк",
  ABSENT: "Операция не найдена в реестре",
  UNCONFIRMED: "Ответ не получен",
  INVALID_RESULT: "Некорректный ответ",
  CONFLICT: "Обнаружено расхождение",
  RECONCILED: "Расхождение устранено",
  MANUAL_QUEUED: "Оператор запросил сверку",
  MANUAL_BUSY: "Запрос оператора во время обработки",
  MANUAL_FINISHED: "Выпуск уже подтверждён",
};

function ExchangeInfo({ task, refresh }: { task: Task; refresh: () => void }) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  async function retry() {
    setBusy(true);
    try {
      const { outcome } = await api("tasks/" + task.id + "/retry", {
        method: "POST",
      });
      setMessage(
        outcome === "BUSY"
          ? "Обработка уже идёт"
          : outcome === "FINISHED"
            ? "Выпуск уже подтверждён"
            : "Сверка запланирована",
      );
      refresh();
    } catch {
      setMessage("Не удалось подтвердить команду. Проверьте историю.");
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="exchange">
      {task.next_at && (
        <>
          <button className="primary" disabled={busy} onClick={retry}>
            Сверить и повторить при необходимости
          </button>
          <small role="status">{message}</small>
          {task.failures > 0 && <small>Ошибок подряд · {task.failures}</small>}
        </>
      )}
      <details>
        <summary>История обмена · {task.events?.length}</summary>
        <ol>
          {task.events
            ?.slice()
            .reverse()
            .map((e, i) => (
              <li key={i} title={e.correlation_id}>
                <time>{new Date(e.at).toISOString().slice(11, 19)}</time>
                <span>
                  {eventLabels[e.kind] ||
                    (e.kind.endsWith("_LATE")
                      ? "Запоздалый ответ пропущен"
                      : e.kind)}
                  <small>
                    {e.actor === "operator" ? "Оператор" : e.kind === "CREATED" ? "Инициатор" : "Система"}
                    {e.correlation_id && " · " + e.correlation_id.slice(0, 8)}
                  </small>
                </span>
              </li>
            ))}
        </ol>
      </details>
    </div>
  );
}

function Create({
  storage,
  close,
  done,
}: {
  storage: string;
  close: () => void;
  done: (id: string) => void;
}) {
  const modal = useRef<HTMLDialogElement>(null);
  const [pending, setPending] = useState(() =>
    JSON.parse(localStorage.getItem(storage) || "null"),
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    modal.current?.showModal();
  }, []);
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const form = new FormData(event.currentTarget);
    const draft = pending || {
      key: crypto.randomUUID(),
      title: String(form.get("title")).trim(),
      content: String(form.get("content")).trim(),
    };
    if (!draft.title || !draft.content) {
      setError("Заполните название и содержание");
      return;
    }
    localStorage.setItem(storage, JSON.stringify(draft));
    setBusy(true);
    setPending(draft);
    try {
      const { id } = await api("tasks", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": draft.key,
        },
        body: JSON.stringify({ title: draft.title, content: draft.content }),
        signal: AbortSignal.timeout(10000),
      });
      localStorage.removeItem(storage);
      done(id);
    } catch (e) {
      if (["Error: 400", "Error: 409"].includes(String(e))) {
        setError("Задание отклонено. Проверьте данные.");
        localStorage.removeItem(storage);
        setPending(null);
      } else
        setError("Ответ не получен. Повтор сохранит тот же идентификатор.");
    } finally {
      setBusy(false);
    }
  }
  return (
    <dialog ref={modal} onCancel={close}>
      <form onSubmit={submit}>
        <div className="intro">
          <h2>Новое задание</h2>
          <button type="button" onClick={close} aria-label="Закрыть">
            <X />
          </button>
        </div>
        <label>
          Название документа
          <input
            name="title"
            autoFocus
            required
            maxLength={120}
            readOnly={!!pending}
            defaultValue={pending?.title}
            placeholder="Например, акт приёма работ"
          />
        </label>
        <label>
          Содержание
          <textarea
            name="content"
            rows={6}
            required
            maxLength={4000}
            readOnly={!!pending}
            defaultValue={pending?.content}
            placeholder="Введите текст документа"
          />
        </label>
        {error && <p role="alert">{error}</p>}
        <button className="primary" disabled={busy}>
          {busy
            ? "Отправляем…"
            : pending
              ? "Повторить отправку"
              : "Отправить на выпуск"}{" "}
          <ArrowRight />
        </button>
      </form>
    </dialog>
  );
}

createRoot(document.getElementById("root")!).render(<App />);
