(() => {
    const metric = document.getElementById("primaryMetric");
    const options = document.getElementById("conversion-options");
    if (!metric || !options) return;

    function updateOptions() {
        options.disabled = metric.value === "EVENTS_PER_USER";
        options.hidden = options.disabled;
    }
    metric.addEventListener("change", updateOptions);
    updateOptions();
})();
