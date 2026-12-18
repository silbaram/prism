(() => {
    const auto = document.getElementById('quality-auto');
    if (!auto) return;
    const error = document.getElementById('quality-error');
    let pending = false;
    async function refresh() {
        if (pending || auto.disabled || !auto.checked || document.hidden) return;
        pending = true;
        try {
            const response = await fetch(location.href, {cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(15000)});
            if (!response.ok) throw new Error();
            const page = new DOMParser().parseFromString(await response.text(), 'text/html');
            const next = page.getElementById('quality-report');
            if (!next) throw new Error();
            if (!auto.checked) return;
            document.getElementById('quality-report').replaceWith(next);
            error.hidden = true;
            if (!page.getElementById('quality-auto')) { auto.checked = false; auto.disabled = true; }
        } catch {
            error.hidden = false;
        } finally {
            pending = false;
        }
    }
    setInterval(refresh, 60000);
    document.addEventListener('visibilitychange', refresh);
    auto.addEventListener('change', refresh);
})();
