(() => {
    const form = document.querySelector('[data-preflight-prioritize]');
    if (!form) return;

    const button = form.querySelector('button');
    const status = form.querySelector('[role="status"]');
    form.addEventListener('submit', event => {
        if (button.disabled) {
            event.preventDefault();
            return;
        }
        status.textContent = 'AI가 조치 순서를 검토하고 있습니다.';
        button.disabled = true;
    });
    window.addEventListener('pageshow', () => {
        status.textContent = '';
        button.disabled = false;
    });
})();
