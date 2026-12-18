(() => {
    const script = document.currentScript;
    const form = document.getElementById('experimentForm');
    if (!form) return;

    const feature = document.getElementById('experiment-feature');
    const variants = document.getElementById('variantsContainer');
    const preview = document.getElementById('feature-preview');
    const previewButton = document.getElementById('preview-feature-settings');
    const status = document.getElementById('feature-preview-status');
    const result = document.getElementById('feature-preview-result');
    let pending;
    let nextInputId = 0;
    const rows = () => Array.from(variants.querySelectorAll('.variant-item'));
    const definitions = new WeakMap();
    // Drafts belong to the current form and row, even if variants are removed or renamed.
    const drafts = new WeakMap();
    let previousKey = feature.value;
    function schema() {
        const option = feature.selectedOptions[0];
        if (!option) return {};
        if (!definitions.has(option)) definitions.set(option, JSON.parse(option.dataset.parameters || '{}'));
        return definitions.get(option);
    }

    const baseline = document.getElementById('feature-baseline');
    const useLive = baseline.querySelector('[data-use-live]');
    const live = () => feature.selectedOptions[0]?.dataset.live;
    const firstParticipant = () => rows().find(row => row.querySelector('.variant-weight').valueAsNumber > 0);

    function updateBaseline() {
        const current = live();
        baseline.hidden = !current;
        if (!current) return;
        const row = firstParticipant();
        const existing = row?.querySelector('[data-settings-value]').value;
        let same = false;
        try {
            const values = JSON.parse(existing);
            same = Object.entries(JSON.parse(current)).every(([key, value]) => values[key] === value);
        } catch {
            // Preserve invalid form input so it can be corrected by the user.
        }
        baseline.querySelector('[data-live-values]').textContent = current;
        baseline.querySelector('[data-baseline-status]').textContent = !row ? '참여할 변형의 가중치를 확인하세요.'
            : same ? '첫 번째 참여 변형이 운영값과 같습니다.'
                : '첫 번째 참여 변형이 운영값과 다릅니다. 실제 대조군은 분석 계획에서 확인하세요.';
        useLive.hidden = !row || same || feature.disabled;
    }

    function inputFor(field, value) {
        if (field.options || typeof field.default === 'boolean') {
            const select = document.createElement('select');
            select.className = 'form-select';
            const choices = field.options || [true, false];
            for (const choice of choices) {
                const label = typeof choice === 'boolean' ? (choice ? '켜짐' : '꺼짐') : choice;
                select.add(new Option(label, String(choice)));
            }
            select.value = String(value);
            return select;
        }

        if (typeof value === 'string' && /[\r\n]/.test(value)) {
            const text = document.createElement('textarea');
            text.className = 'form-control';
            text.rows = 3;
            text.maxLength = 500;
            text.value = value;
            return text;
        }

        const input = document.createElement('input');
        input.className = 'form-control';
        input.type = typeof field.default === 'number' ? 'number' : 'text';
        input.value = value;
        if (input.type === 'number') {
            input.required = true;
            input.min = '-2147483648';
            input.max = '2147483647';
            input.step = '1';
        } else {
            input.maxLength = 500;
        }
        return input;
    }

    function renderRow(row, fields) {
        const panel = row.querySelector('[data-variant-settings]');
        const raw = panel.querySelector('[data-settings-value]');
        const rawLabel = panel.querySelector('[data-settings-raw-label]');
        const controls = panel.querySelector('[data-settings-fields]');
        panel.hidden = feature.value === '';
        controls.replaceChildren();
        if (panel.hidden) return;

        let overrides;
        try {
            overrides = JSON.parse(raw.value || '{}');
            if (!overrides || Array.isArray(overrides) || typeof overrides !== 'object' ||
                Object.entries(overrides).some(([key, value]) => !Object.hasOwn(fields, key) ||
                    typeof value !== typeof fields[key].default || (fields[key].options && !fields[key].options.includes(value)))) {
                throw new Error('Invalid overrides');
            }
        } catch {
            rawLabel.hidden = false;
            controls.hidden = true;
            return;
        }

        rawLabel.hidden = true;
        controls.hidden = false;
        // The server-rendered textarea keeps the original overrides even after editing its value.
        const copied = row.dataset.copiedFeature === feature.value ? JSON.parse(raw.defaultValue || '{}') : null;
        let group = controls;
        if (window.PrismVisualEditor && !copied && Object.values(fields).every(field => field.visual)) {
            const details = document.createElement('details');
            details.className = 've-raw';
            const summary = document.createElement('summary');
            summary.textContent = '화면 설정값 보기' + (feature.disabled ? '' : ' · 직접 입력');
            group = document.createElement('div');
            group.className = 'prism-variant-fields mt-2';
            details.append(summary, group);
            details.addEventListener('invalid', () => { details.open = true; }, true);
            controls.append(details);
        }
        const inputs = Object.entries(fields).map(([key, field]) => {
            const container = document.createElement('div');
            const label = document.createElement('label');
            label.className = 'form-label';
            label.textContent = key;
            const initial = Object.hasOwn(overrides, key) ? overrides[key] : field.default;
            const input = inputFor(field, initial);
            // Preserve the original line endings when another field changes. Browsers normalize CRLF to LF.
            const displayed = input.value;
            const read = () => input.value === displayed ? initial
                : typeof field.default === 'boolean' ? input.value === 'true'
                    : typeof field.default === 'number' ? input.valueAsNumber : input.value;
            input.id = `variant-setting-${++nextInputId}`;
            input.disabled = feature.disabled;
            if (field.visual) {
                input.dataset.visual = field.visual;
                window.PrismVisualEditor?.validateInput(input);
            }
            label.htmlFor = input.id;
            container.append(label, input);
            if (copied) {
                const original = Object.hasOwn(copied, key) ? copied[key] : field.default;
                const previous = document.createElement('small');
                previous.className = 'form-text text-break';
                previous.id = input.id + '-original';
                previous.textContent = '복제한 값 · ' + JSON.stringify(original);
                input.setAttribute('aria-describedby', previous.id);
                const compare = () => { previous.hidden = read() === original; };
                input.addEventListener('input', compare);
                compare();
                container.append(previous);
            }
            group.append(container);
            return {key, input, read};
        });
        function writeValues() {
            raw.value = JSON.stringify(Object.fromEntries(inputs.map(({key, read}) => [key, read()])));
        }
        if (!feature.disabled) {
            inputs.forEach(({input}) => input.addEventListener('input', writeValues));
            writeValues();
        }
    }

    useLive.addEventListener('click', () => {
        const row = firstParticipant();
        if (!row || !live() || feature.disabled) return;
        row.querySelector('[data-settings-value]').value = live();
        renderRow(row, schema());
        clearPreview();
    });

    function clearPreview(event) {
        updateBaseline();
        if (event?.target.matches('[data-visual]')) {
            window.PrismVisualEditor?.updateField(event.target);
        } else if (!event?.target.closest('[data-settings-fields]')) {
            window.PrismVisualEditor?.sync(feature.value, schema(), rows(), feature.disabled);
        }
        pending?.abort();
        pending = undefined;
        previewButton.disabled = false;
        preview.hidden = feature.value === '';
        status.textContent = '';
        result.replaceChildren();
    }

    function renderPreview(items) {
        result.replaceChildren();
        for (const item of items) {
            const card = document.createElement('div');
            const heading = document.createElement('h4');
            heading.textContent = item.name;
            const values = document.createElement('dl');
            for (const [key, value] of Object.entries(item.values)) {
                const term = document.createElement('dt');
                term.textContent = key;
                const definition = document.createElement('dd');
                definition.textContent = typeof value === 'string' ? value || '빈 문자열' : JSON.stringify(value);
                values.append(term, definition);
            }
            card.append(heading, values);
            result.append(card);
        }
    }

    rows().forEach(row => renderRow(row, schema()));
    clearPreview();
    feature.addEventListener('change', () => {
        if (previousKey === feature.value) return;
        const first = firstParticipant();
        const fields = schema();
        for (const row of rows()) {
            const raw = row.querySelector('[data-settings-value]');
            const byKey = drafts.get(row) ?? new Map();
            if (previousKey) byKey.set(previousKey, raw.value);
            raw.value = byKey.get(feature.value) ?? (row === first ? live() || '' : '');
            drafts.set(row, byKey);
            renderRow(row, fields);
        }
        previousKey = feature.value;
        clearPreview();
    });
    variants.addEventListener('input', clearPreview);
    variants.addEventListener('change', event => {
        if (!event.target.matches('[data-settings-value]')) return;
        renderRow(event.target.closest('.variant-item'), schema());
        clearPreview();
    });
    new MutationObserver(mutations => {
        const fields = schema();
        for (const mutation of mutations) {
            for (const node of mutation.addedNodes) {
                if (node.nodeType === Node.ELEMENT_NODE && node.matches('.variant-item')) renderRow(node, fields);
            }
        }
        clearPreview();
    }).observe(variants, {childList: true});

    previewButton.addEventListener('click', async () => {
        const invalid = variants.querySelector('[data-settings-fields] :invalid');
        if (invalid) {
            invalid.reportValidity();
            return;
        }
        const request = new AbortController();
        pending = request;
        previewButton.disabled = true;
        result.replaceChildren();
        status.textContent = '전달할 설정을 확인하고 있습니다.';
        const body = {
            featureKey: feature.value,
            variants: rows().map(row => ({
                name: row.querySelector('input[type="text"]').value,
                settingsJson: row.querySelector('[data-settings-value]').value
            }))
        };
        try {
            const csrf = form.querySelector('[name="_csrf"]');
            const response = await fetch(script.dataset.previewUrl, {
                method: 'POST',
                headers: {'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf.value},
                body: JSON.stringify(body),
                signal: request.signal
            });
            const content = await response.json();
            if (request.signal.aborted) return;
            if (!response.ok) {
                status.textContent = content.message || '미리보기 요청에 실패했습니다.';
                return;
            }
            renderPreview(content);
            status.textContent = '변형별로 SDK에 전달되는 설정입니다.';
        } catch {
            if (!request.signal.aborted) status.textContent = '미리보기 요청에 실패했습니다.';
        } finally {
            if (pending === request) {
                pending = undefined;
                previewButton.disabled = false;
            }
        }
    });
})();
