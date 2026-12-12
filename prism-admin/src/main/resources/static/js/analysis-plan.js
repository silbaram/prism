(() => {
    const metric = document.getElementById("primaryMetric");
    const options = document.getElementById("conversion-options");
    if (!metric || !options) return;

    const hours = document.getElementById("outcomeHours");
    const currency = document.getElementById("revenueCurrency");
    const help = document.getElementById("metric-help");
    const conversionHelp = help.textContent;
    let customHours = hours.value;
    function updateOptions() {
        if (!hours.readOnly) customHours = hours.value;
        const fixed = metric.selectedOptions[0].dataset.hours;
        hours.readOnly = Boolean(fixed);
        hours.max = fixed || "720";
        hours.value = fixed || customHours;
        const money = metric.value === "NET_REVENUE_PER_USER";
        currency.disabled = !money;
        currency.required = money;
        document.getElementById("revenue-options").hidden = !money;
        if (money) {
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
    window.addEventListener("pageshow", updateOptions);
    metric.addEventListener("change", updateOptions);
    updateOptions();
})();
