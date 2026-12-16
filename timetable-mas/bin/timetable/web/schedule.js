(() => {
    'use strict';

    const schedule = document.getElementById('schedule');
    const filters = document.getElementById('filters');
    const select = document.getElementById('owner-select');
    const label = document.getElementById('owner-label');
    const tabs = Array.from(filters.querySelectorAll('button[data-kind]'));
    const panels = Array.from(schedule.querySelectorAll('[data-owner]'));
    const byId = new Map(panels.map(panel => [panel.id, panel]));
    const lastOwner = new Map();
    const mobile = window.matchMedia('(max-width: 700px)');
    const version = document.querySelector('[data-version]');
    const versionPath = version.getAttribute('href');
    const initialOwner = byId.get(new URLSearchParams(location.search).get('owner')) || panels[0];
    const changes = document.getElementById('changes');
    let current;
    let chosenDay;

    function renderDay() {
        const day = chosenDay ?? (mobile.matches ? '0' : 'week');
        for (const view of current.querySelectorAll('[data-view]')) view.hidden = view.dataset.view !== day;
        for (const button of current.querySelectorAll('button[data-day]')) {
            button.setAttribute('aria-pressed', String(button.dataset.day === day));
        }
    }

    function openOwner(panel) {
        const kind = panel.dataset.owner;
        if (!current || current.dataset.owner !== kind) {
            const tab = tabs.find(button => button.dataset.kind === kind);
            label.textContent = tab.dataset.label;
            for (const button of tabs) button.setAttribute('aria-pressed', String(button === tab));
            const options = panels.filter(owner => owner.dataset.owner === kind)
                .map(owner => new Option(owner.querySelector('h2').textContent, owner.id));
            select.replaceChildren(...options);
        }
        if (current) current.hidden = true;
        current = panel;
        current.hidden = false;
        current.querySelector('.day-controls').hidden = false;
        lastOwner.set(kind, panel);
        select.value = panel.id;
        version.setAttribute('href', versionPath + '?owner=' + encodeURIComponent(panel.id));
        renderDay();
    }

    function chooseOwner(panel, reveal = false) {
        if (panel !== current) {
            openOwner(panel);
            history.pushState(null, '', '#' + encodeURIComponent(panel.id));
        }
        if (reveal) {
            schedule.scrollIntoView({block: 'start'});
            panel.querySelector('h2').focus({preventScroll: true});
        }
    }

    function fragment() {
        try { return decodeURIComponent(location.hash.slice(1)); }
        catch (_) { return ''; }
    }

    function followFragment() {
        const id = fragment();
        const target = id ? byId.get(id) : initialOwner;
        if (target && target !== current) openOwner(target);
        if (changes && id === 'changes') changes.open = true;
    }

    // незапланированная ситуация: форма работает, только когда страницу отдаёт сервер расписания
    const incident = document.getElementById('incident');
    if (incident && document.body.hasAttribute('data-live')) {
        const form = document.getElementById('incident-form');
        const kind = document.getElementById('incident-kind');
        const who = document.getElementById('incident-who');
        const day = document.getElementById('incident-day');
        const from = document.getElementById('incident-from');
        const to = document.getElementById('incident-to');
        const status = document.getElementById('incident-status');
        const options = Array.from(document.getElementById('incident-options').content.children);
        const fields = Array.from(form.querySelectorAll('[data-incident-field]'));
        const buttons = Array.from(form.querySelectorAll('button'));

        const refresh = () => {
            const optimize = kind.value === 'optimize';
            for (const field of fields) field.hidden = optimize;
            if (who.dataset.kind !== kind.value) {
                who.replaceChildren(...options.filter(o => o.dataset.kind === kind.value).map(o => o.cloneNode(true)));
                who.dataset.kind = kind.value;
            }
            from.disabled = day.value === '*';
            to.disabled = day.value === '*' || from.value === '';
            if (from.value && Number(to.value) < Number(from.value)) to.value = from.value;
        };

        const send = async (url, body, waiting) => {
            for (const button of buttons) button.disabled = true;
            status.className = 'incident-status';
            status.textContent = waiting;
            try {
                const response = await fetch(url, {method: 'POST', body, headers: {'Content-Type': 'text/plain; charset=utf-8'}});
                const text = await response.text();
                status.textContent = text;
                status.classList.add(response.ok ? 'check-ok' : 'check-alert');
                if (response.ok) {
                    sessionStorage.setItem('incident-status', text);
                    sessionStorage.setItem('incident-form', JSON.stringify([kind.value, who.value, day.value, from.value, to.value]));
                    setTimeout(() => location.reload(), 500);
                }
            } catch (error) {
                status.textContent = 'Сервер расписания недоступен: ' + error.message;
                status.classList.add('check-alert');
            } finally {
                for (const button of buttons) button.disabled = false;
            }
        };

        form.addEventListener('change', refresh);
        form.addEventListener('submit', event => {
            event.preventDefault();
            let command = kind.value;
            if (command !== 'optimize') {
                let spec = day.value;
                if (spec !== '*' && from.value) spec += from.value + (Number(to.value) > Number(from.value) ? '-' + to.value : '');
                command += ' ' + who.value + ' ' + spec;
            }
            send('/incident', command, 'Агенты ищут выход…');
        });
        document.getElementById('deanery-run').addEventListener('click',
            () => send('/deanery', '', 'Деканат пересчитывает консультации…'));
        const fieldsSaved = JSON.parse(sessionStorage.getItem('incident-form') || 'null');
        if (fieldsSaved) {
            kind.value = fieldsSaved[0];
            refresh();
            [who.value, day.value, from.value, to.value] = fieldsSaved.slice(1);
            sessionStorage.removeItem('incident-form');
        }
        const saved = sessionStorage.getItem('incident-status');
        if (saved) {
            status.textContent = saved;
            status.classList.add('check-ok');
            sessionStorage.removeItem('incident-status');
        }
        refresh();
        incident.hidden = false;
    }

    const print = document.getElementById('print');
    print.hidden = false;
    print.addEventListener('click', () => window.print());
    if (changes && fragment() === 'changes') changes.open = true;
    const changesLink = document.querySelector('a[href="#changes"]');
    if (changesLink) changesLink.addEventListener('click', () => { changes.open = true; });
    if (panels.length === 0) return;

    panels.forEach(panel => { panel.hidden = true; });
    openOwner(byId.get(fragment()) || initialOwner);
    filters.hidden = false;
    document.body.classList.add('schedule-ready');

    for (const tab of tabs) {
        tab.addEventListener('click', () => {
            const kind = tab.dataset.kind;
            chooseOwner(lastOwner.get(kind) || panels.find(panel => panel.dataset.owner === kind));
        });
    }
    select.addEventListener('change', () => chooseOwner(byId.get(select.value)));
    schedule.addEventListener('click', event => {
        const day = event.target.closest('button[data-day]');
        if (day) {
            chosenDay = day.dataset.day;
            renderDay();
        }
    });
    // ссылки на группу, преподавателя или аудиторию есть и в карточках занятий, и в таблице консультаций
    document.addEventListener('click', event => {
        const link = event.target.closest('a[data-go]');
        if (link && byId.has(link.dataset.go) && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) {
            event.preventDefault();
            chooseOwner(byId.get(link.dataset.go), true);
        }
    });
    window.addEventListener('hashchange', followFragment);
    window.addEventListener('popstate', followFragment);
    mobile.addEventListener('change', renderDay);

    const dialog = document.getElementById('student-dialog');
    if (!dialog) return;
    const input = document.getElementById('student-code');
    const status = document.getElementById('student-status');
    const results = document.getElementById('student-results');
    const limit = 12;
    const normalize = text => text.toLocaleLowerCase('ru').replace(/[–—]/g, '-').trim();
    const students = Array.from(document.getElementById('student-data').content.children).map(button => ({
        button, code: normalize(button.firstElementChild.textContent), group: normalize(button.lastElementChild.textContent)
    }));

    function search() {
        const query = normalize(input.value);
        if (!query) {
            results.replaceChildren();
            status.textContent = 'Можно ввести часть кода.';
            return;
        }
        const matches = students.filter(student => student.code.includes(query) || student.group.includes(query));
        const exact = matches.findIndex(student => student.code === query);
        if (exact > 0) matches.unshift(matches.splice(exact, 1)[0]);
        results.replaceChildren(...matches.slice(0, limit).map(student => student.button.cloneNode(true)));
        status.textContent = matches.length > limit ? 'Показано ' + limit + ' из ' + matches.length + '. Уточните запрос.'
            : matches.length ? 'Найдено: ' + matches.length : 'Совпадений нет. Проверьте код или название группы.';
    }

    function openStudent(button) {
        const panel = byId.get(button.dataset.go);
        if (panel) {
            dialog.close();
            chooseOwner(panel, true);
        }
    }

    document.getElementById('open-student').addEventListener('click', () => {
        search();
        dialog.showModal();
        input.select();
    });
    input.addEventListener('input', search);
    input.addEventListener('keydown', event => {
        const first = results.firstElementChild;
        if (event.key === 'ArrowDown' && first) {
            event.preventDefault();
            first.focus();
        }
        if (event.key === 'Enter' && first && (results.childElementCount === 1 ||
            normalize(first.firstElementChild.textContent) === normalize(input.value))) {
            event.preventDefault();
            openStudent(first);
        }
    });
    results.addEventListener('click', event => {
        const button = event.target.closest('button[data-go]');
        if (button) openStudent(button);
    });
})();
