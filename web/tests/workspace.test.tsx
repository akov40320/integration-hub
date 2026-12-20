import { afterEach, beforeEach, expect, it, vi } from "vitest";
import {
  cleanup,
  fireEvent,
  render,
  screen,
  within,
} from "@testing-library/react";
import { App } from "../src/main";

const draft = {
  key: "00000000-0000-4000-8000-000000000001",
  title: "Акт",
  content: "Оборудование",
};
const stamp = "2026-03-15T21:15:30Z";
const task = {
  ...draft,
  id: "t1",
  status: "QUEUED",
  created_at: stamp,
  next_at: stamp,
};
const ok = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status });
let posts: RequestInit[];
let lookupStatus: number;
let operator: boolean;
let current: Record<string, unknown> | undefined;
let outcome: string;

beforeEach(() => {
  posts = [];
  lookupStatus = 200;
  operator = false;
  current = undefined;
  outcome = "REJECTED";
  HTMLDialogElement.prototype.showModal = function () {
    this.open = true;
  };
  vi.stubGlobal(
    "fetch",
    vi.fn(async (path: string, init: RequestInit) => {
      if (path === "/api/me")
        return ok({
          operator,
          id: operator ? "operator" : "anna",
          name: "Тест",
        });
      if (path.startsWith("/api/register?"))
        return ok({
          rows: current ? [current] : [],
          total: current ? 1 : 0,
          matches: current ? 1 : 0,
          page: 1,
          counts: { active: 0, deferred: 0 },
        });
      if (path === "/api/tasks/t1") return ok(current);
      if (path === "/api/tasks/t1/retry") return ok({ outcome });
      if (path.startsWith("/api/submissions/")) {
        if (lookupStatus === 200) current = task;
        return ok({ id: "t1" }, lookupStatus);
      }
      if (path === "/api/tasks") {
        posts.push(init);
        if (init.headers && "X-Correction-Of" in init.headers)
          return ok({}, 409);
        if (posts.length === 1) throw new TypeError("response lost");
        current = task;
        return ok({ id: "t1" });
      }
      throw Error(path);
    }),
  );
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  localStorage.clear();
});

async function startNew() {
  fireEvent.click(await screen.findByRole("button", { name: "Новое задание" }));
  fireEvent.change(screen.getByLabelText("Название документа"), {
    target: { value: draft.title },
  });
  fireEvent.change(screen.getByLabelText("Содержание"), {
    target: { value: draft.content },
  });
  return screen.getByRole("button", {
    name: "Отправить на выпуск",
  }) as HTMLButtonElement;
}
async function lose() {
  const view = render(<App />);
  fireEvent.click(await startNew());
  await screen.findByText(/Ответ не получен\./);
  view.unmount();
  render(<App />);
  fireEvent.click(
    await screen.findByRole("button", { name: "Проверить отправку" }),
  );
  return within(screen.getByRole("dialog"));
}

it("после перезагрузки находит сохранённое задание без второго POST", async () => {
  const dialog = await lose();
  fireEvent.click(dialog.getByRole("button", { name: "Проверить отправку" }));
  await screen.findByText(draft.content);
  expect(posts).toHaveLength(1);
  expect(localStorage.length).toBe(0);
  expect(fetch).toHaveBeenCalledWith(
    "/api/submissions/" +
      (posts[0].headers as Record<string, string>)["Idempotency-Key"],
    expect.anything(),
  );
});

it("при отсутствии записи повторяет прежнее намерение с тем же ключом", async () => {
  lookupStatus = 404;
  const dialog = await lose();
  fireEvent.click(dialog.getByRole("button", { name: "Проверить отправку" }));
  await screen.findByText(/пока не найдено/);
  fireEvent.click(dialog.getByRole("button", { name: "Повторить отправку" }));
  await screen.findByText(draft.content);
  expect(posts[1].headers).toEqual(posts[0].headers);
  expect(posts[1].body).toEqual(posts[0].body);
  expect(localStorage.length).toBe(0);
});

it("после явного подтверждения создаёт независимое поручение, сохраняя первое", async () => {
  const dialog = await lose();
  fireEvent.click(dialog.getByRole("button", { name: "Закрыть" }));
  const submit = await startNew();
  expect(submit.disabled).toBe(true);
  fireEvent.click(screen.getByRole("checkbox"));
  fireEvent.click(submit);
  await screen.findByText(draft.content);
  expect(posts[1].headers).not.toEqual(posts[0].headers);
  expect(localStorage.length).toBe(1);
  expect(JSON.parse(localStorage.getItem(localStorage.key(0)!)!).key).toBe(
    (posts[0].headers as Record<string, string>)["Idempotency-Key"],
  );
});

it("читает старый черновик только своего профиля", async () => {
  localStorage.setItem("submission-anna", JSON.stringify(draft));
  localStorage.setItem(
    "submission-ivan",
    JSON.stringify({ ...draft, title: "Чужой акт" }),
  );
  render(<App />);
  await screen.findByText("Ответ не получен");
  expect(screen.queryByText("Чужой акт")).toBeNull();
});

it("не передаёт задание без сохранённого ключа", async () => {
  vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
    throw Error("quota");
  });
  render(<App />);
  fireEvent.click(await startNew());
  await screen.findByText(/Не удалось сохранить ключ/);
  expect(posts).toHaveLength(0);
});

it("при конкурирующем исправлении возвращает к исходной карточке", async () => {
  current = { ...task, status: "REJECTED", rejection: "Исправьте текст" };
  render(<App />);
  fireEvent.click(await screen.findByText("Создать исправление"));
  fireEvent.click(screen.getByRole("button", { name: "Отправить на выпуск" }));
  await screen.findByText(/уже есть исправление/);
  fireEvent.click(screen.getByText("Открыть исходное задание"));
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(localStorage.length).toBe(0);
  expect(posts).toHaveLength(1);
});

it.each(["REJECTED", "ISSUED"])(
  "различает итог ручной команды %s",
  async (status) => {
    operator = true;
    outcome = status;
    current = {
      ...task,
      content: null,
      events: [{ kind: "MANUAL_" + status, actor: "operator", at: stamp }],
    };
    render(<App />);
    fireEvent.click(await screen.findByText(/Сверить и повторить/));
    const msg = await screen.findByRole("status");
    expect(msg.textContent).toBe(
      status === "REJECTED"
        ? "Документ отклонён. Повтор остановлен"
        : "Выпуск уже подтверждён",
    );
    if (status === "REJECTED")
      expect(screen.queryByText("Выпуск уже подтверждён")).toBeNull();
  },
);

it("показывает срок сверки, дату, источник и обе стороны конфликта", async () => {
  operator = true;
  current = {
    ...task,
    content: null,
    events: [
      {
        kind: "CONFLICT",
        source: "CALLBACK",
        actor: "system",
        at: stamp,
        prior_status: "ISSUED",
        prior_number: 1001,
        incoming_status: "ISSUED",
        incoming_number: 1002,
        correlation_id: "abcd1234",
        incoming_event: "abcd1234",
      },
    ],
  };
  render(<App />);
  await screen.findByText(/Плановая проверка.*2026.*UTC/);
  expect(screen.getByText(/Было.*1001/)).toBeTruthy();
  expect(screen.getByText(/Получено.*1002/)).toBeTruthy();
  expect(screen.getByText(/Система.*Уведомление/)).toBeTruthy();
  expect(screen.getAllByText(/Событие abcd1234/)).toHaveLength(1);
  expect(document.querySelector("li time")!.textContent).toContain("2026");
});

it("оставляет доступ к обеим отправкам, когда ответы потеряны в двух вкладках", async () => {
  const view = render(<App />);
  fireEvent.click(await startNew());
  await screen.findByText(/Ответ не получен\./);
  fireEvent.click(screen.getByLabelText("Закрыть"));
  const other = { ...draft, title: "Другой акт" };
  localStorage.setItem("submission-anna:" + other.key, JSON.stringify(other));
  fireEvent(window, new StorageEvent("storage"));
  await screen.findByText("Другой акт");
  expect(screen.getAllByText("Ответ не получен")).toHaveLength(2);
  view.unmount();
  render(<App />);
  expect(await screen.findAllByText("Ответ не получен")).toHaveLength(2);
});

it("при ручной команде и сверке показывает общий идентификатор попытки", async () => {
  operator = true;
  current = {
    ...task,
    content: null,
    events: ["MANUAL_QUEUED", "CHECK"].map((kind) => ({
      kind,
      at: stamp,
      actor: kind === "CHECK" ? "system" : "operator",
      correlation_id: "abcd1234-1234",
    })),
  };
  render(<App />);
  expect(await screen.findAllByText(/Попытка abcd1234/)).toHaveLength(2);
});
