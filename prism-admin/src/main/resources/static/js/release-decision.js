(() => {
    const panel = document.querySelector('#feature-release [data-reason-panel]');
    if (!panel) return;
    const form = panel.closest('form');
    const reason = panel.querySelector('textarea');
    function update() {
        const choice = form.querySelector('input[name="choice"]:checked');
        const required = choice?.dataset.reasonRequired === 'true';
        panel.hidden = !required;
        reason.disabled = !required;
        reason.required = required;
    }
    form.addEventListener('change', update);
    window.addEventListener('pageshow', update);
    update();
})();
