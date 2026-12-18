(() => {
    const metric = document.getElementById("primaryMetric");
    const options = document.getElementById("conversion-options");
    if (!metric || !options) return;

    const hours = document.getElementById("outcomeHours");
    const currency = document.getElementById("revenueCurrency");
    const help = document.getElementById("metric-help");
    const conversionHelp = help.textContent;
    const builder = document.getElementById("metric-builder");
    const name = document.getElementById("metricName");
    const numerator = document.getElementById("numerator");
    const denominator = document.getElementById("denominator");
    const preview = document.getElementById("metric-preview");

    function updatePreview() {
        if (builder.disabled) return;
        const orderBasis = denominator.options[0];
        orderBasis.disabled = !["NET_REVENUE", "ITEMS"].includes(numerator.value);
        if (orderBasis.disabled && denominator.value === orderBasis.value) denominator.value = "USERS";
        const orders = numerator.value !== "EVENTS";
        denominator.options[2].textContent = orders ? "유효 구매자 수" : "목표 달성 사용자 수";
        const code = orders && currency.value ? " · " + currency.value.toUpperCase() : "";
        preview.textContent = (name.value.trim() || "새 지표") + " = " + numerator.selectedOptions[0].textContent +
            " ÷ " + denominator.selectedOptions[0].textContent + code + " · " + (hours.value || "—") + "시간 · v1";
    }
    let customHours = hours.value;
    function updateOptions() {
        if (!hours.readOnly) customHours = hours.value;
        const fixed = metric.selectedOptions[0].dataset.hours;
        hours.readOnly = Boolean(fixed);
        hours.max = fixed || "720";
        hours.value = fixed || customHours;
        const custom = metric.value === "CUSTOM";
        builder.disabled = builder.hidden = !custom;
        updatePreview();
        const orders = custom && numerator.value !== "EVENTS";
        const money = metric.value === "NET_REVENUE_PER_USER" || orders;
        currency.disabled = !money;
        currency.required = money;
        document.getElementById("revenue-options").hidden = !money;
        if (custom) {
            help.textContent = orders
                ? "수집 마감 전 전액 환불한 주문은 제외하고, 부분 환불액은 순매출에서 차감합니다. 모든 주문에 금액과 동일 통화가 필요합니다." +
                  (numerator.value === "ITEMS" ? " 구매 시 최초 상품 수(itemCount)를 보내세요. 부분 환불은 수량을 바꾸지 않습니다." : "")
                : "목표 이벤트를 반복 횟수만큼 셉니다. 환불은 횟수에 영향을 주지 않습니다.";
        } else if (money) {
            help.textContent = "첫 7일간 주문에서 수집 마감 전 환불을 차감하고, 미구매자도 분모에 넣습니다. 목표 주문에 금액이 없거나 통화가 다르면 채택이 차단됩니다.";
        } else if (fixed) {
            help.textContent = `첫 노출 ${Number(fixed) - 24}시간 후부터 ${fixed}시간 직전까지 목표 행동을 한 사용자 비율입니다. 재방문을 보려면 방문 이벤트를 목표로 정하세요.`;
        } else {
            help.textContent = metric.value === "EVENTS_PER_USER"
                ? "반복 행동을 모두 세고, 목표 이벤트가 없는 사용자도 0회로 포함합니다." : conversionHelp;
        }
        options.disabled = metric.value !== "CONVERSION_RATE";
        options.hidden = options.disabled;
    }
    for (const button of builder.querySelectorAll("[data-metric]")) {
        button.addEventListener("click", () => {
            name.value = button.textContent;
            numerator.value = button.dataset.metric;
            denominator.value = "VALID_ORDERS";
            hours.value = "168";
            updateOptions();
            currency.focus();
        });
    }
    numerator.addEventListener("change", updateOptions);
    for (const input of [name, denominator, hours, currency]) input.addEventListener("input", updatePreview);
    window.addEventListener("pageshow", updateOptions);
    metric.addEventListener("change", updateOptions);
    updateOptions();
})();
