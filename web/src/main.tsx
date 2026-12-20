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
  AlertCircle,
  ListChecks,
  AlarmClock,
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
  problem?: string;
  deferred: boolean;
  deferred_until?: string;
  defer_reason?: string;
  revision: number;
  rejection?: string;
  correction_of?: string;
  corrected?: boolean;
  corrections?: Task[];
  events?: {
    note?: string;
    deadline?: string;
    kind: string;
    at: string;
    correlation_id?: string;
    actor: string;
    source?: string;
    external_version?: number;
    prior_status?: string;
    prior_number?: number;
    prior_issued_at?: string;
    incoming_status?: string;
    incoming_number?: number;
    incoming_issued_at?: string;
    incoming_event?: string;
  }[];
};
const problems: Record<string, string> = {
  WAITING: "Ожидание более 5 минут",
  FAILURES: "Ошибки обмена",
  UNREADABLE: "Нечитаемый результат",
  CONFLICT: "Расхождение данных",
  FOLLOW_UP: "Повторная проверка",
};
type Scope = "all" | "active" | "deferred" | "report";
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
let viewer = "";
async function api(url: string, options: RequestInit = {}) {
  const res = await fetch("/api/" + url, {
    ...options,
    headers: {
      "X-Hub": "1",
      ...(viewer ? { "X-Viewer": viewer } : {}),
      ...options.headers,
    },
  });
  if (!res.ok) throw new Error(String(res.status));
  return res.json();
}

export function App() {
  const [user, setUser] = useState<User>();
  const [failed, setFailed] = useState(false);
  const [menu, setMenu] = useState(false);
  async function login(id?: string) {
    viewer = "";
    setFailed(false);
    setMenu(false);
    setUser(undefined);
    try {
      const data = id
        ? await api("demo/" + id, { method: "POST" })
        : await api("me");
      viewer = data.id;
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
  const [scope, setScope] = useState<Scope>("all");
  const report = scope === "report",
    queue = scope === "active" || scope === "deferred";
  const [page, setPage] = useState(1);
  const [stats, setStats] = useState({
    total: 0,
    matches: 0,
    generated: "",
    counts: { active: 0, deferred: 0 },
  });
  const [correction, setCorrection] = useState<Task>();
  const [from, setFrom] = useState(day.slice(0, 8) + "01");
  const [to, setTo] = useState(day);
  const [query, setQuery] = useState("");
  const [rows, setRows] = useState<Task[]>([]);
  const [selected, select] = useState("");
  const [task, setTask] = useState<Task>();
  const [error, setError] = useState("");
  const [copied, setCopied] = useState(false);
  const draftKey = "submission-" + user.id;
  const [saved, setSaved] = useState(() => draftsFor(draftKey));
  const [resume, setResume] = useState<Draft>();
  const [open, setOpen] = useState(false);
  useEffect(() => {
    function update() {
      setSaved(draftsFor(draftKey));
    }
    window.addEventListener("storage", update);
    return () => window.removeEventListener("storage", update);
  }, [draftKey]);
  function closeForm() {
    setOpen(false);
    setResume(undefined);
    setCorrection(undefined);
    setSaved(draftsFor(draftKey));
  }
  const [rev, refresh] = useState(0);
  const [ready, setReady] = useState(false);
  const path =
    "register?" +
    new URLSearchParams({
      scope,
      q: query,
      page: String(page),
      ...(report ? { from, to } : {}),
    });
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
        const res = await api(path);
        list = res.rows;
        const id = list.find((t) => t.id === selected)?.id || list[0]?.id;
        const current = id ? await api("tasks/" + id) : undefined;
        if (!live) return;
        setRows(list);
        setStats(res);
        setPage(res.page);
        setTask(current);
        setReady(true);
        setError("");
      } catch (e) {
        if (!live) return;
        if (String(e) === "Error: 401") {
          setRows([]);
          setTask(undefined);
          setReady(false);
        }
        setError(
          String(e) === "Error: 401"
            ? "Сессия истекла. Обновите страницу."
            : "Нет связи с приложением. Повторяем подключение…",
        );
      }
      if (live)
        timer = window.setTimeout(
          read,
          list.some((t) => t.status === "QUEUED" || t.status === "ACCEPTED")
            ? 1400
            : user.operator
              ? 3000
              : 5000,
        );
    }
    void read();
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [path, selected, rev, query]);
  function switchTab(value: Scope) {
    if (scope === value) return;
    setScope(value);
    setPage(1);
    select("");
    setQuery("");
    setRows([]);
    setTask(undefined);
    setReady(false);
  }
  function related(id: string) {
    setScope("all");
    setPage(1);
    setQuery(id);
    select(id);
  }
  const visible = rows;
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
              className={scope === "all" ? "on" : ""}
              onClick={() => switchTab("all")}
            >
              <Files />
              Задания
            </button>
            {user.operator && (
              <button
                className={queue ? "on" : ""}
                onClick={() => switchTab("active")}
              >
                <ListChecks />
                Проблемы
                {stats.counts.active > 0 && (
                  <b className="badge">{stats.counts.active}</b>
                )}
              </button>
            )}
            <button
              className={report ? "on" : ""}
              onClick={() => switchTab("report")}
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
              {queue
                ? "Проблемы обмена"
                : report
                  ? "Отчёт о выпуске"
                  : user.operator
                    ? "Все задания"
                    : "Мои задания"}
            </h1>
            <p>
              {queue
                ? "Отсрочка меняет очередь оператора. Автоматическая сверка продолжается."
                : report
                  ? "По дате фактического выпуска · UTC"
                  : "Выпуск документов и отслеживание результатов"}
            </p>
          </div>
          {!user.operator && !report && (
            <button
              className="primary"
              onClick={() => {
                setCorrection(undefined);
                setOpen(true);
              }}
            >
              <Plus />
              Новое задание
            </button>
          )}
        </div>
        {!user.operator && !report && (
          <>
            {saved.warning && <p role="alert">{saved.warning}</p>}
            {saved.items.map((d) => (
              <div className="pending" key={d.key}>
                <div>
                  <strong>Ответ не получен</strong>
                  <p>{d.title}</p>
                </div>
                <button
                  onClick={() => {
                    setResume(d);
                    setOpen(true);
                  }}
                >
                  Проверить отправку <ArrowRight />
                </button>
              </div>
            ))}
          </>
        )}
        {queue && (
          <div className="segments">
            <button
              className={scope === "active" ? "chosen" : ""}
              onClick={() => switchTab("active")}
            >
              <AlertCircle />
              Активные · {stats.counts.active}
            </button>
            <button
              className={scope === "deferred" ? "chosen" : ""}
              onClick={() => switchTab("deferred")}
            >
              <AlarmClock />
              Отложенные · {stats.counts.deferred}
            </button>
          </div>
        )}
        {error && <p role="alert">{error}</p>}
        {report && (
          <section className="period">
            <label>
              С
              <input
                type="date"
                value={from}
                onChange={(e) => {
                  setPage(1);
                  setFrom(e.target.value);
                }}
              />
            </label>
            <label>
              По
              <input
                type="date"
                value={to}
                onChange={(e) => {
                  setPage(1);
                  setTo(e.target.value);
                }}
              />
            </label>
            <strong>
              Выпущено за период · {error || !ready ? "—" : stats.total}
            </strong>
          </section>
        )}
        <div className="grid">
          <section>
            <div className="search">
              <Search />
              <input
                aria-label="Поиск"
                maxLength={200}
                placeholder="Название, номер или ID операции"
                value={query}
                onChange={(e) => {
                  setPage(1);
                  setQuery(e.target.value);
                }}
              />
            </div>
            <div className="head row">
              <span>Документ</span>
              <span>
                {scope === "deferred" ? "До" : report ? "Выпущен" : "Создано"},
                UTC
              </span>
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
                      {queue && t.problem
                        ? problems[t.problem]
                        : t.status === "REJECTED"
                          ? t.corrected
                            ? "Исправление отправлено"
                            : "Требуется исправление"
                          : t.document_number
                            ? "№ " + t.document_number
                            : "Ожидает номера"}
                    </small>
                  </div>
                </div>
                <time>
                  {date(
                    scope === "deferred" && t.deferred_until
                      ? t.deferred_until
                      : report
                        ? t.issued_at
                        : t.created_at,
                  )}
                </time>
                {t.status === "REJECTED" ? (
                  <span className="pill rejected">
                    <AlertCircle />
                    Отклонено
                  </span>
                ) : (
                  <span className={t.document_number ? "pill success" : "pill"}>
                    {t.document_number ? <CircleCheck /> : <Clock3 />}
                    {t.document_number ? "Выполнено" : "В работе"}
                  </span>
                )}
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
                      : queue
                        ? scope === "active"
                          ? "Нет активных проблем"
                          : "Нет отложенных проблем"
                        : report
                          ? "Нет выпусков за период"
                          : "Заданий пока нет"}
                </h3>
                {ready && !report && !query && !user.operator && (
                  <p>Создайте задание для выпуска первого документа.</p>
                )}
              </div>
            )}
            {ready && stats.matches > 0 && (
              <div className="paging">
                <small>
                  {20 * (page - 1) + 1}–{20 * (page - 1) + visible.length} из{" "}
                  {stats.matches}
                </small>
                {stats.matches > 20 && (
                  <>
                    <button
                      disabled={page === 1}
                      onClick={() => setPage(page - 1)}
                    >
                      Назад
                    </button>
                    <button
                      disabled={page * 20 >= stats.matches}
                      onClick={() => setPage(page + 1)}
                    >
                      Далее
                    </button>
                  </>
                )}
              </div>
            )}
          </section>
          <section className="details">
            <h2>Карточка задания</h2>
            {task ? (
              <div className="body">
                {task.rejection ? (
                  <div className="result rejected">
                    <AlertCircle />
                    <div>
                      <small>Документ не выпущен</small>
                      <strong>Отклонено</strong>
                    </div>
                  </div>
                ) : (
                  <div
                    className={
                      "result " + (task.document_number ? "issued" : "")
                    }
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
                )}
                <h3>{task.title}</h3>
                {task.content && <p className="content">{task.content}</p>}
                {task.rejection && (
                  <div className="rejection">
                    <p>
                      {user.operator
                        ? "Окончательный отказ по содержанию. Повторы остановлены."
                        : task.corrections?.length
                          ? "Исправление отправлено отдельным поручением."
                          : task.rejection}
                    </p>
                    {!user.operator && !task.corrections?.length && (
                      <button
                        className="primary"
                        onClick={() => {
                          setCorrection(task);
                          setOpen(true);
                        }}
                      >
                        Создать исправление
                      </button>
                    )}
                  </div>
                )}
                {task.correction_of && (
                  <button
                    className="related"
                    onClick={() => related(task.correction_of!)}
                  >
                    Открыть исходное задание <ArrowRight />
                  </button>
                )}
                {task.corrections?.map((c) => (
                  <button
                    key={c.id}
                    className="related"
                    onClick={() => related(c.id)}
                  >
                    Исправление ·{" "}
                    {c.document_number ? "№ " + c.document_number : c.title}{" "}
                    <ArrowRight />
                  </button>
                ))}
                {!task.document_number && !task.rejection && (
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
            {stats.generated && <>Сформирован {date(stats.generated)} UTC. </>}
            Поздние подтверждения могут изменить итог за прошлые периоды.
          </p>
        )}
      </main>
      {open && (
        <Create
          storage={draftKey}
          original={correction}
          initial={resume}
          hasOthers={saved.items.length > 0}
          close={closeForm}
          done={(id) => {
            closeForm();
            setPage(1);
            select(id);
            setQuery(resume || correction ? id : "");
            refresh(rev + 1);
          }}
        />
      )}
    </>
  );
}

const eventLabels: Record<string, string> = {
  DEFERRED: "Разбор отложен",
  REJECTED: "Отказ по содержанию",
  CORRECTED: "Создано исправление",
  CHECK_STALE: "При сверке получены устаревшие сведения",
  CALLBACK_STALE: "Устаревшее событие пропущено",
  CREATED: "Задание сохранено",
  SEND: "Отправка поручения",
  CHECK: "Запрос состояния",
  SEND_APPLIED: "Ответ сервиса принят",
  CHECK_APPLIED: "Состояние получено при сверке",
  CALLBACK_APPLIED: "Получен результат выпуска",
  CALLBACK_IGNORED: "Повтор результата без изменений",
  CHECK_IGNORED: "Изменений нет",
  EXPIRED: "Срок попытки истёк",
  ABSENT: "Операция не найдена в реестре",
  UNCONFIRMED: "Ответ не получен",
  INVALID_RESULT: "Некорректный ответ",
  CONFLICT: "Обнаружено расхождение",
  RECONCILED: "Расхождение устранено",
  MANUAL_QUEUED: "Оператор запросил сверку",
  MANUAL_BUSY: "Запрос оператора во время обработки",
  MANUAL_FINISHED: "Обработка уже завершена",
  MANUAL_ISSUED: "Выпуск уже подтверждён",
  MANUAL_REJECTED: "Документ отклонён. Повтор остановлен",
};

const historyDate = (stamp: string) =>
  new Date(stamp).toLocaleString("ru-RU", {
    timeZone: "UTC",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  }) + " UTC";
const sourceLabels: Record<string, string> = {
  SEND: "Отправка",
  CHECK: "Сверка",
  CALLBACK: "Уведомление",
};
const states: Record<string, string> = {
  ACCEPTED: "Принято",
  QUEUED: "Ожидает отправки",
  REJECTED: "Отказ",
  ABSENT: "Запись отсутствует",
  CONFLICT: "Конфликт данных",
  ISSUED: "Выпуск",
};
function describeResult(status: string, num?: number, at?: string) {
  return [
    states[status] || status,
    num && "№ " + num,
    at &&
      historyDate(at).replace(
        " UTC",
        "." + new Date(at).toISOString().slice(20, 23) + " UTC",
      ),
  ]
    .filter(Boolean)
    .join(" · ");
}
function referenceLabel(kind: string, source?: string) {
  if (kind === "CREATED") return "Ключ";
  if (kind === "CORRECTED") return "Исправление";
  if (source === "CALLBACK" || kind.startsWith("CALLBACK_")) return "Событие";
  return "Попытка";
}
function ExchangeInfo({ task, refresh }: { task: Task; refresh: () => void }) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const [revision, setRevision] = useState<number>();
  const [minutes, setMinutes] = useState(15);
  const [reason, setReason] = useState("");
  async function defer(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    if (busy || !reason.trim()) return;
    setBusy(true);
    try {
      await api("tasks/" + task.id + "/defer", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ revision, minutes, reason: reason.trim() }),
      });
      setRevision(undefined);
      setReason("");
      setMessage("");
    } catch (error) {
      setMessage(
        String(error) === "Error: 409"
          ? "Состояние изменилось. Проверьте карточку."
          : "Не удалось отложить разбор.",
      );
      setRevision(undefined);
    } finally {
      setBusy(false);
      refresh();
    }
  }
  async function retry() {
    setBusy(true);
    try {
      const { outcome } = await api("tasks/" + task.id + "/retry", {
        method: "POST",
      });
      setMessage(
        outcome === "BUSY"
          ? "Обработка уже идёт"
          : outcome === "ISSUED"
            ? eventLabels.MANUAL_ISSUED
            : outcome === "REJECTED"
              ? eventLabels.MANUAL_REJECTED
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
      {task.problem && (
        <div className={"problem " + (task.deferred ? "snoozed" : "")}>
          <strong>{problems[task.problem]}</strong>
          {task.deferred && task.deferred_until && (
            <>
              <div>Отложено до {historyDate(task.deferred_until)}</div>
              <p>{task.defer_reason}</p>
            </>
          )}
          {!task.deferred &&
            (revision === undefined ? (
              <button
                className="later"
                onClick={() => {
                  setRevision(task.revision);
                  setMessage("");
                }}
              >
                <AlarmClock />
                Отложить разбор
              </button>
            ) : (
              <form onSubmit={defer}>
                <div className="options">
                  {[5, 15, 30, 60].map((m) => (
                    <button
                      type="button"
                      aria-pressed={minutes === m}
                      key={m}
                      onClick={() => setMinutes(m)}
                    >
                      {m} мин
                    </button>
                  ))}
                </div>
                <label>
                  Причина отсрочки
                  <textarea
                    required
                    maxLength={500}
                    rows={2}
                    placeholder="Что нужно проверить?"
                    value={reason}
                    onChange={(e) => setReason(e.target.value)}
                  />
                </label>
                <button
                  type="submit"
                  className="primary"
                  disabled={busy || !reason.trim()}
                >
                  Отложить на {minutes} мин
                </button>
                <button type="button" onClick={() => setRevision(undefined)}>
                  Отмена
                </button>
              </form>
            ))}
        </div>
      )}
      {task.next_at && (
        <>
          <button className="primary" disabled={busy} onClick={retry}>
            Сверить и повторить при необходимости
          </button>
          <small>Плановая проверка · {historyDate(task.next_at)}</small>
          {task.failures > 0 && <small>Ошибок подряд · {task.failures}</small>}
        </>
      )}
      {message && <small role="status">{message}</small>}
      <details>
        <summary>История обмена · {task.events?.length}</summary>
        <ol>
          {task.events
            ?.slice()
            .reverse()
            .map((e, i) => (
              <li key={i} title={e.correlation_id}>
                <time dateTime={e.at}>{historyDate(e.at)}</time>
                <span>
                  {eventLabels[e.kind] ||
                    (e.kind.endsWith("_LATE")
                      ? "Запоздалый ответ пропущен"
                      : e.kind)}
                  <small>
                    {e.actor === "operator"
                      ? "Оператор"
                      : e.actor in people
                        ? people[e.actor as keyof typeof people]
                        : e.kind === "CREATED"
                          ? "Инициатор"
                          : "Система"}
                    {e.source && " · " + (sourceLabels[e.source] || e.source)}
                    {e.external_version && " · v" + e.external_version}
                    {e.correlation_id &&
                      " · " +
                        referenceLabel(e.kind, e.source) +
                        " " +
                        e.correlation_id.slice(0, 8)}
                  </small>
                  {e.prior_status &&
                    (e.kind === "CONFLICT" ||
                      e.kind === "RECONCILED" ||
                      e.kind === "ABSENT" ||
                      e.kind.endsWith("_STALE")) && (
                      <small>
                        Было ·{" "}
                        {describeResult(
                          e.prior_status,
                          e.prior_number,
                          e.prior_issued_at,
                        )}
                      </small>
                    )}
                  {e.incoming_status && (
                    <small>
                      Получено ·{" "}
                      {describeResult(
                        e.incoming_status,
                        e.incoming_number,
                        e.incoming_issued_at,
                      )}
                    </small>
                  )}
                  {e.incoming_event &&
                    e.incoming_event !== e.correlation_id && (
                      <small title={e.incoming_event}>
                        Событие · {e.incoming_event.slice(0, 8)}
                      </small>
                    )}
                  {e.note && <small>{e.note}</small>}
                  {e.deadline && <small>До {historyDate(e.deadline)}</small>}
                </span>
              </li>
            ))}
        </ol>
      </details>
    </div>
  );
}

type Draft = {
  key: string;
  correctionOf?: string;
  title: string;
  content: string;
};
function draftsFor(prefix: string) {
  const items: Draft[] = [];
  let warning = "";
  try {
    for (const name of Object.keys(localStorage)) {
      if (name !== prefix && !name.startsWith(prefix + ":")) continue;
      try {
        const d = JSON.parse(localStorage.getItem(name) || "null");
        if (
          typeof d?.key !== "string" ||
          typeof d.title !== "string" ||
          typeof d.content !== "string" ||
          (name !== prefix && name !== prefix + ":" + d.key)
        )
          throw Error();
        items.push(d);
      } catch {
        warning =
          "Не удалось прочитать одну из сохранённых отправок. Проверьте реестр.";
      }
    }
  } catch {
    warning =
      "Хранилище браузера недоступно. Для безопасной отправки разрешите сохранение данных.";
  }
  return { items, warning };
}

function Create({
  original,
  storage,
  initial,
  close,
  done,
  hasOthers,
}: {
  original?: Task;
  storage: string;
  initial?: Draft;
  close: () => void;
  done: (id: string) => void;
  hasOthers: boolean;
}) {
  const modal = useRef<HTMLDialogElement>(null);
  const [pending, setPending] = useState(initial);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [blocked, setBlocked] = useState(false);
  const [ack, setAck] = useState(false);
  useEffect(() => {
    modal.current?.showModal();
  }, []);
  function forget(d: Draft) {
    try {
      localStorage.removeItem(storage + ":" + d.key);
      // A pre-upgrade browser may still have the single legacy slot.
      if (JSON.parse(localStorage.getItem(storage) || "null")?.key === d.key)
        localStorage.removeItem(storage);
    } catch {
      /* Keeping a key is safe. A later lookup returns the same task. */
    }
  }
  async function check() {
    if (!pending || busy) return;
    setBusy(true);
    try {
      const { id } = await api(
        "submissions/" + encodeURIComponent(pending.key),
        { signal: AbortSignal.timeout(10000) },
      );
      forget(pending);
      done(id);
    } catch (e) {
      setError(
        String(e) === "Error: 404"
          ? "Задание пока не найдено. Повторите отправку с тем же ключом."
          : "Проверить отправку не удалось. Попробуйте ещё раз.",
      );
    } finally {
      setBusy(false);
    }
  }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || blocked || (!pending && hasOthers && !ack)) return;
    const form = new FormData(event.currentTarget);
    const draft = pending || {
      key: crypto.randomUUID(),
      correctionOf: original?.id,
      title: String(form.get("title")).trim(),
      content: String(form.get("content")).trim(),
    };
    if (!draft.title || !draft.content) {
      setError("Заполните название и содержание");
      return;
    }
    if (!pending) {
      try {
        localStorage.setItem(storage + ":" + draft.key, JSON.stringify(draft));
      } catch {
        setError(
          "Не удалось сохранить ключ. Задание не отправлено. Проверьте хранилище браузера.",
        );
        return;
      }
    }
    setBusy(true);
    setPending(draft);
    setError("");
    try {
      const { id } = await api("tasks", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": draft.key,
          ...(draft.correctionOf
            ? { "X-Correction-Of": draft.correctionOf }
            : {}),
        },
        body: JSON.stringify({ title: draft.title, content: draft.content }),
        signal: AbortSignal.timeout(10000),
      });
      forget(draft);
      done(id);
    } catch (e) {
      const status = String(e);
      if (["Error: 400", "Error: 404", "Error: 409"].includes(status)) {
        forget(draft);
        setBlocked(true);
        setError(
          status === "Error: 409" && draft.correctionOf
            ? "У исходного задания уже есть исправление. Откройте его из карточки."
            : "Задание не принято. Проверьте данные и реестр перед новой отправкой.",
        );
      } else
        setError(
          "Ответ не получен. Проверьте отправку или повторите её с тем же ключом.",
        );
    } finally {
      setBusy(false);
    }
  }
  return (
    <dialog ref={modal} onCancel={(e) => (busy ? e.preventDefault() : close())}>
      <form onSubmit={submit}>
        <div className="intro">
          <h2>
            {original || pending?.correctionOf
              ? "Исправление документа"
              : pending
                ? "Проверка отправки"
                : "Новое задание"}
          </h2>
          <button
            type="button"
            disabled={busy}
            onClick={close}
            aria-label="Закрыть"
          >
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
            defaultValue={pending?.title ?? original?.title}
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
            defaultValue={pending?.content ?? original?.content}
            placeholder="Введите текст документа"
          />
        </label>
        {error && <p role="alert">{error}</p>}
        {!pending && hasOthers && (
          <label className="ack">
            <input
              type="checkbox"
              checked={ack}
              onChange={(e) => setAck(e.target.checked)}
            />
            Предыдущий документ мог быть выпущен. Хочу создать отдельное
            поручение.
          </label>
        )}
        {blocked ? (
          <button
            type="button"
            className="primary"
            onClick={() =>
              pending?.correctionOf ? done(pending.correctionOf) : close()
            }
          >
            {pending?.correctionOf
              ? "Открыть исходное задание"
              : "Вернуться в реестр"}
          </button>
        ) : (
          <>
            {pending && (
              <button
                className="primary"
                disabled={busy}
                type="button"
                onClick={check}
              >
                Проверить отправку
              </button>
            )}
            <button
              type="submit"
              className={pending ? "secondary" : "primary"}
              disabled={busy || (!pending && hasOthers && !ack)}
            >
              {busy
                ? "Ожидаем ответ…"
                : pending
                  ? "Повторить отправку"
                  : "Отправить на выпуск"}{" "}
              <ArrowRight />
            </button>
          </>
        )}
      </form>
    </dialog>
  );
}

const root = document.getElementById("root");
if (root) createRoot(root).render(<App />);
