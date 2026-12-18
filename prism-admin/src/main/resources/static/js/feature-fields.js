(() => {
    const raw = document.getElementById('feature-parameters');
    // Preserve submitted JSON verbatim on validation errors, including duplicate names.
    if (!raw || raw.value) return;
    const editor = document.getElementById('feature-editor');
    const json = document.getElementById('feature-json');
    const fields = document.getElementById('feature-fields');
    const add = document.getElementById('feature-add');
    const template = document.getElementById('feature-field');

    function update() {
        const settings = Object.create(null);
        const assigned = new Set();
        for (const row of fields.children) {
            const key = row.querySelector('[data-field-key]');
            const value = row.querySelector('[data-field-value]');
            const type = row.querySelector('[data-field-type]').value;
            const choices = row.querySelector('[data-field-options] input');
            key.setCustomValidity(Object.hasOwn(settings, key.value) ? '항목 이름이 중복됩니다.' : '');
            const field = {default: value.value};
            const slot = row.querySelector('[data-field-visual]');
            slot.setCustomValidity(assigned.has(slot.value) ? '이미 연결한 화면 요소입니다.' : '');
            if (slot.value) {
                field.visual = slot.value;
                assigned.add(slot.value);
            }
            if (type === 'integer') field.default = value.valueAsNumber;
            if (type === 'boolean') field.default = value.checked;
            if (type === 'text' && choices.value.trim()) {
                field.options = choices.value.split(',').map(item => item.trim());
            }
            const {choices: tokens, limit} = slot.selectedOptions[0].dataset;
            const unsafe = text => !text.trim() || text.length > Number(limit) || /[<>\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(text);
            value.setCustomValidity(Number(limit) && unsafe(value.value) ? '문구와 길이를 확인하세요. 최대 ' + limit + '자입니다.' : '');
            const invalid = tokens && (!field.options || field.options.some(item => !tokens.split(',').includes(item)));
            const duplicate = field.options && new Set(field.options).size !== field.options.length;
            choices.setCustomValidity(duplicate ? '선택지에 중복된 값이 있습니다.' :
                field.options?.length > 20 ? '선택지는 최대 20개입니다.' :
                invalid ? '허용 선택지 · ' + tokens :
                Number(limit) && field.options?.some(unsafe) ? '문구 선택지와 길이를 확인하세요.' :
                field.options && !field.options.includes(field.default) ? '선택지에 기본값을 포함하세요.' : '');
            settings[key.value] = field;
        }
        raw.value = JSON.stringify(settings, null, 2);
        toggleExample();
        add.disabled = fields.childElementCount >= 20;
        fields.querySelectorAll('[data-field-remove]').forEach(button => {
            button.disabled = fields.childElementCount === 1;
        });
    }

    function addField() {
        const row = template.content.firstElementChild.cloneNode(true);
        const type = row.querySelector('[data-field-type]');
        const value = row.querySelector('[data-field-value]');
        type.addEventListener('change', () => {
            const isNumber = type.value === 'integer';
            const isBoolean = type.value === 'boolean';
            value.type = isBoolean ? 'checkbox' : isNumber ? 'number' : 'text';
            value.className = isBoolean ? 'form-check-input d-block' : 'form-control';
            value.required = isNumber;
            value.min = '-2147483648';
            value.max = '2147483647';
            value.value = isNumber ? '0' : '';
            value.checked = false;
            row.querySelector('[data-field-options]').hidden = type.value !== 'text';
            update();
        });
        const slot = row.querySelector('[data-field-visual]');
        let previous = slot.selectedOptions[0];
        slot.addEventListener('change', () => {
            const {sample, choices, limit} = slot.selectedOptions[0].dataset;
            type.disabled = Boolean(slot.value);
            const options = row.querySelector('[data-field-options] input');
            if (slot.value) {
                const next = slot.value === 'showBanner' ? 'boolean' : 'text';
                if (type.value !== next) {
                    type.value = next;
                    type.dispatchEvent(new Event('change'));
                    options.value = '';
                    if (next === 'boolean') value.checked = sample === 'true';
                }
                if (previous.dataset.choices) options.value = '';
                if (choices) {
                    if (!options.value.trim()) options.value = choices.split(',').join(', ');
                    if (!choices.split(',').includes(value.value)) value.value = sample;
                } else if (next === 'text' && (!value.value || value.value === previous.dataset.sample || previous.dataset.choices)) {
                    value.value = sample;
                }
            }
            previous = slot.selectedOptions[0];
            value.required = type.value === 'integer' || Boolean(slot.value && type.value === 'text');
            value.maxLength = Number(limit) || 500;
            update();
        });
        row.querySelector('[data-field-remove]').addEventListener('click', () => {
            row.remove();
            update();
        });
        fields.append(row);
        update();
        return row;
    }

    fields.addEventListener('input', update);
    add.addEventListener('click', addField);
    document.getElementById('feature-mode').addEventListener('click', () => {
        // Raw mode supports option sets that contain commas and preserves the complete definition.
        editor.remove();
        example.hidden = true;
        json.hidden = false;
        raw.required = true;
        raw.focus();
    });
    const example = document.getElementById('feature-example');
    const key = document.getElementById('feature-key');
    const description = document.getElementById('feature-description');
    function toggleExample() {
        const row = fields.firstElementChild;
        example.hidden = Boolean(key.value || description.value || !editor.isConnected ||
            fields.childElementCount !== 1 || row.querySelector('[data-field-type]').value !== 'text' ||
            row.querySelector('[data-field-visual]').value || row.querySelector('[data-field-key]').value ||
            row.querySelector('[data-field-value]').value ||
            row.querySelector('[data-field-options] input').value);
    }
    document.getElementById('fill-checkout').addEventListener('click', () => {
        toggleExample();
        if (example.hidden) return;
        key.value = 'checkout.summary';
        description.value = '결제 화면의 주문 요약';
        fields.querySelector('[data-field-key]').value = 'layout';
        fields.querySelector('[data-field-value]').value = 'standard';
        fields.querySelector('[data-field-options] input').value = 'standard, compact, wide';
        update();
        key.focus();
    });
    document.getElementById('fill-visual').addEventListener('click', () => {
        toggleExample();
        if (example.hidden) return;
        key.value = 'checkout.visual';
        description.value = '주문 요약 화면 편집';
        const slots = fields.querySelectorAll('[data-field-visual] option[value]:not([value=""])');
        slots.forEach((option, index) => {
            const row = index ? addField() : fields.firstElementChild;
            row.querySelector('[data-field-key]').value = option.value;
            const select = row.querySelector('[data-field-visual]');
            select.value = option.value;
            select.dispatchEvent(new Event('change'));
        });
        key.focus();
    });
    key.addEventListener('input', toggleExample);
    description.addEventListener('input', toggleExample);
    addField();
    raw.required = false;
    json.hidden = true;
    editor.hidden = false;
})();
