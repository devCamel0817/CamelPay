"use strict";

const byId = (id) => document.getElementById(id);
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
let selectedOrderId = null;
let paymentId = null;
let busy = false;

function notify(message, error = false) {
    const feedback = byId("feedback");
    feedback.textContent = message;
    feedback.classList.toggle("error", error);
    feedback.hidden = false;
}

function requireId(value, label) {
    const id = value.trim();
    if (!uuidPattern.test(id)) throw new Error(label + "는 올바른 UUID 형식으로 입력해 주세요.");
    return id;
}

function readAmount() {
    const value = byId("amount").value.trim();
    if (!/^[0-9]+$/.test(value)) throw new Error("금액은 소수점 없는 양의 정수로 입력해 주세요.");
    const amount = BigInt(value);
    if (amount <= 0n || amount > 9223372036854775807n) {
        throw new Error("금액은 1원부터 9,223,372,036,854,775,807원까지 입력할 수 있습니다.");
    }
    return amount;
}

function money(value) {
    return BigInt(value).toLocaleString("ko-KR") + "원";
}

// JSON 문자열은 그대로 두고 정수 토큰만 문자열로 읽어 Java long의 정밀도를 보존한다.
function parseApiJson(raw) {
    const tokens = /"(?:[^"\\]|\\.)*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
    return JSON.parse(raw.replace(tokens, (token) =>
        /^-?\d+$/.test(token) ? JSON.stringify(token) : token));
}

function recordRequest(method, path, status, body, response, failed) {
    const item = document.createElement("details");
    item.className = "activity-item" + (failed ? " failed" : "");
    const summary = document.createElement("summary");
    const time = document.createElement("time");
    time.dateTime = new Date().toISOString();
    time.textContent = new Date().toLocaleTimeString("ko-KR", { hour12: false });
    const result = document.createElement("strong");
    result.textContent = status;
    const route = document.createElement("span");
    route.textContent = method + " " + path;
    summary.append(time, result, route);
    const detail = document.createElement("pre");
    detail.textContent = "요청\n" + method + " " + path + (body ? "\n" + body : "")
        + "\n\n응답\n" + response;
    item.append(summary, detail);
    const list = byId("activity-list");
    list.prepend(item);
    while (list.children.length > 12) list.lastElementChild.remove();
    byId("activity-empty").hidden = true;
    byId("activity-count").textContent = list.children.length;
}

async function request(path, method = "GET", body) {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 15000);
    let response;
    let raw;
    try {
        response = await fetch(path, {
            method,
            headers: body ? { "Content-Type": "application/json", "Accept": "application/json" }
                : { "Accept": "application/json" },
            body,
            cache: "no-store",
            signal: controller.signal
        });
        raw = await response.text();
    } catch (error) {
        const message = error.name === "AbortError"
            ? "응답 대기 시간이 초과되었습니다."
            : "서버에 연결할 수 없습니다.";
        recordRequest(method, path, "연결 오류", body, message, true);
        throw new Error(message + (method === "POST"
            ? " 생성 결과는 아직 확인되지 않았습니다. 자동 재요청은 하지 않았습니다."
            : " 서버 실행 상태를 확인해 주세요."));
    } finally {
        clearTimeout(timeout);
    }
    recordRequest(method, path, String(response.status), body, raw, !response.ok);
    let data;
    try {
        data = parseApiJson(raw);
    } catch {
        throw new Error("서버 응답을 읽을 수 없습니다. 요청 · 응답 기록에서 원문을 확인해 주세요.");
    }
    if (!response.ok) {
        throw new Error((data.detail || "요청을 처리하지 못했습니다.") + " (HTTP " + response.status + ")");
    }
    return data;
}

async function perform(action) {
    if (busy) return;
    busy = true;
    document.querySelectorAll("button").forEach((button) => { button.disabled = true; });
    document.querySelector("main").setAttribute("aria-busy", "true");
    byId("feedback").hidden = true;
    try {
        await action();
    } catch (error) {
        notify(error.message, true);
    } finally {
        busy = false;
        document.querySelectorAll("button").forEach((button) => { button.disabled = false; });
        document.querySelector("main").setAttribute("aria-busy", "false");
    }
}

function clearPayment() {
    paymentId = null;
    byId("payment-result").hidden = true;
    byId("payment-status").hidden = true;
    byId("payment-empty").hidden = false;
    byId("payment-id").value = "";
}

function renderOrder(order) {
    if (selectedOrderId !== order.id) clearPayment();
    selectedOrderId = order.id;
    byId("selected-order-id").textContent = order.id;
    byId("order-amount").textContent = money(order.orderAmount);
    byId("order-created-at").textContent = "생성 " + new Date(order.createdAt).toLocaleString("ko-KR");
    byId("order-summary").hidden = false;
    byId("order-id").value = order.id;
}

function renderPayment(payment) {
    paymentId = payment.id;
    // 직접 조회한 결제가 다른 주문에 속하면 이전 주문 요약을 숨긴다.
    if (selectedOrderId !== payment.orderId) {
        selectedOrderId = null;
        byId("order-summary").hidden = true;
    }
    byId("order-id").value = payment.orderId;
    byId("payment-id").value = payment.id;
    byId("payment-amount").textContent = money(payment.requestedAmount);
    byId("approved-amount").textContent = money(payment.approvedAmount);
    byId("canceled-amount").textContent = money(payment.canceledAmount);
    byId("remaining-amount").textContent = money(payment.remainingAmount);
    byId("result-payment-id").textContent = payment.id;
    byId("result-order-id").textContent = payment.orderId;
    byId("payment-created-at").textContent = "생성 " + new Date(payment.createdAt).toLocaleString("ko-KR");
    const labels = { READY: "승인 전", APPROVED: "승인 완료", PARTIALLY_CANCELED: "부분 취소", CANCELED: "취소 완료" };
    byId("payment-status").textContent = (labels[payment.status] || "상태 확인 필요") + " · " + payment.status;
    byId("payment-status").hidden = false;
    byId("payment-empty").hidden = true;
    byId("payment-result").hidden = false;
}

byId("order-form").addEventListener("submit", (event) => {
    event.preventDefault();
    perform(async () => {
        const merchantId = requireId(byId("merchant-id").value, "판매자 ID");
        const buyerRef = byId("buyer-ref").value.trim();
        if (!buyerRef || buyerRef.length > 100) throw new Error("구매자 참조는 공백이 아닌 1~100자로 입력해 주세요.");
        const amount = readAmount();
        // 정수 금액을 Number로 변환하지 않고 JSON의 숫자 리터럴로 전송한다.
        const body = '{"merchantId":' + JSON.stringify(merchantId)
            + ',"buyerRef":' + JSON.stringify(buyerRef) + ',"amount":' + amount.toString() + '}';
        const order = await request("/api/orders", "POST", body);
        renderOrder(order);
        notify("주문을 저장했습니다. 오른쪽에서 결제를 생성해 보세요.");
    });
});

byId("payment-form").addEventListener("submit", (event) => {
    event.preventDefault();
    perform(async () => {
        const orderId = requireId(byId("order-id").value, "주문 ID");
        const payment = await request("/api/payments", "POST", JSON.stringify({ orderId }));
        renderPayment(payment);
        notify("결제를 생성했습니다. 현재 상태는 READY이며 아직 승인되지 않았습니다.");
    });
});

byId("load-order").addEventListener("click", () => {
    perform(async () => {
        const orderId = requireId(byId("order-id").value, "주문 ID");
        renderOrder(await request("/api/orders/" + encodeURIComponent(orderId)));
        notify("저장된 주문을 조회했습니다.");
    });
});

byId("lookup-form").addEventListener("submit", (event) => {
    event.preventDefault();
    perform(async () => {
        const id = requireId(byId("payment-id").value, "결제 ID");
        renderPayment(await request("/api/payments/" + encodeURIComponent(id)));
        notify("저장된 결제 상태를 조회했습니다.");
    });
});

async function copyId(value) {
    if (!value) return;
    try {
        await navigator.clipboard.writeText(value);
        notify("ID를 복사했습니다.");
    } catch {
        notify("자동 복사를 사용할 수 없습니다. 표시된 ID를 선택해 복사해 주세요.", true);
    }
}

byId("copy-order").addEventListener("click", () => copyId(selectedOrderId));
byId("copy-payment").addEventListener("click", () => copyId(paymentId));
