const adminMenu = document.querySelector('[data-admin-menu]');
if (adminMenu) {
    const menu = document.getElementById(adminMenu.getAttribute('aria-controls'));
    const shell = document.body;
    shell.classList.add('prism-menu-enhanced');
    function setMenuOpen(open) {
        menu.classList.toggle('prism-nav-open', open);
        adminMenu.setAttribute('aria-expanded', String(open));
    }
    adminMenu.addEventListener('click', () => setMenuOpen(adminMenu.getAttribute('aria-expanded') !== 'true'));
    shell.addEventListener('keydown', event => {
        if (event.key === 'Escape' && adminMenu.offsetParent && adminMenu.getAttribute('aria-expanded') === 'true') {
            setMenuOpen(false);
            adminMenu.focus();
        }
    });
}
