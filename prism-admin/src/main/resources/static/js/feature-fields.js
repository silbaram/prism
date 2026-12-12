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
        for (const row of fields.children) {
            const key = row.querySelector('[data-field-key]');
            const value = row.querySelector('[data-field-value]');
            const type = row.querySelector('[data-field-type]').value;
            const choices = row.querySelector('[data-field-options] input');
            key.setCustomValidity(Object.hasOwn(settings, key.value) ? '항목 이름이 중복됩니다.' : '');
            const field = {default: value.value};
            if (type === 'integer') field.default = value.valueAsNumber;
            if (type === 'boolean') field.default = value.checked;
            if (type === 'text' && choices.value.trim()) {
                field.options = choices.value.split(',').map(item => item.trim());
            }
            choices.setCustomValidity(field.options && !field.options.includes(field.default)
                ? '선택지에 기본값을 포함하세요.' : '');
            settings[key.value] = field;
        }
        raw.value = JSON.stringify(settings, null, 2);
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
        row.querySelector('[data-field-remove]').addEventListener('click', () => {
            row.remove();
            update();
        });
        fields.append(row);
        update();
    }

    fields.addEventListener('input', update);
    add.addEventListener('click', addField);
    document.getElementById('feature-mode').addEventListener('click', () => {
        // Raw mode supports option sets that contain commas and preserves the complete definition.
        editor.remove();
        json.hidden = false;
        raw.required = true;
        raw.focus();
    });
    addField();
    raw.required = false;
    json.hidden = true;
    editor.hidden = false;
})();
