(() => {
    const form = document.querySelector('[data-result-explanation]');
    if (!form) return;
    const button = form.querySelector('button');
    const status = document.getElementById('explanation-loading');
    const idleLabel = button.textContent;

    form.addEventListener('submit', event => {
        if (button.disabled) {
            event.preventDefault();
            return;
        }
        status.textContent = '현재 집계를 확인하고 해설을 준비하고 있습니다.';
        button.textContent = '해설 불러오는 중';
        button.disabled = true;
    });
    window.addEventListener('pageshow', () => {
        status.textContent = '';
        button.textContent = idleLabel;
        button.disabled = false;
    });
    if (location.hash === '#experiment-explanation' && document.querySelector('[data-explanation-ready]')) {
        document.getElementById('experiment-explanation').focus({preventScroll: true});
    }
})();
