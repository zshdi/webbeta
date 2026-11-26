/**
 * Lab.json 编辑器内置 SVG 图标。
 * 所有图标使用 currentColor，便于跟随主题和控件状态动态着色。
 */
(function () {
  const symbols = `
    <svg class="icon-sprite" aria-hidden="true">
      <symbol id="lab-icon-menu" viewBox="0 0 24 24"><path d="M4 6h16M4 12h16M4 18h16"/></symbol>
      <symbol id="lab-icon-flask" viewBox="0 0 24 24"><path d="M9 3h6M10 3v6l-5.5 9.2A1.8 1.8 0 0 0 6 21h12a1.8 1.8 0 0 0 1.5-2.8L14 9V3"/><path d="M7.5 16h9"/></symbol>
      <symbol id="lab-icon-import" viewBox="0 0 24 24"><path d="M4 7h6l2 2h8v10a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z"/><path d="M12 12v6m-3-3 3 3 3-3"/></symbol>
      <symbol id="lab-icon-export" viewBox="0 0 24 24"><path d="M5 4h11l3 3v13H5z"/><path d="M8 4v6h8V4M8 20v-6h8v6"/></symbol>
      <symbol id="lab-icon-save" viewBox="0 0 24 24"><path d="M5 4h11l3 3v13H5z"/><path d="M8 4v6h8V4M9 16h6"/></symbol>
      <symbol id="lab-icon-copy" viewBox="0 0 24 24"><rect x="8" y="8" width="11" height="12" rx="1"/><path d="M16 8V4H5v12h3"/></symbol>
      <symbol id="lab-icon-eye" viewBox="0 0 24 24"><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6z"/><circle cx="12" cy="12" r="2.5"/></symbol>
      <symbol id="lab-icon-edit" viewBox="0 0 24 24"><path d="M4 20h4l11-11-4-4L4 16zM13.5 6.5l4 4"/></symbol>
      <symbol id="lab-icon-back" viewBox="0 0 24 24"><path d="m15 5-7 7 7 7"/></symbol>
      <symbol id="lab-icon-sun" viewBox="0 0 24 24"><circle cx="12" cy="12" r="4"/><path d="M12 2v2m0 16v2M2 12h2m16 0h2M4.9 4.9l1.4 1.4m11.4 11.4 1.4 1.4m0-14.2-1.4 1.4M6.3 17.7l-1.4 1.4"/></symbol>
      <symbol id="lab-icon-moon" viewBox="0 0 24 24"><path d="M20 15.5A8.5 8.5 0 0 1 8.5 4 8.5 8.5 0 1 0 20 15.5z"/></symbol>
      <symbol id="lab-icon-settings" viewBox="0 0 24 24"><circle cx="12" cy="12" r="3"/><path d="M19 12a7 7 0 0 0-.1-1l2-1.5-2-3.4-2.4 1A7 7 0 0 0 15 6.2L14.7 3h-4L10.4 6.2A7 7 0 0 0 8.8 7L6.4 6.1l-2 3.4 2 1.5a7 7 0 0 0 0 2l-2 1.5 2 3.4 2.4-1a7 7 0 0 0 1.6.9l.3 3.2h4l.3-3.2a7 7 0 0 0 1.6-.9l2.4 1 2-3.4-2-1.5a7 7 0 0 0 0-1z"/></symbol>
      <symbol id="lab-icon-folder" viewBox="0 0 24 24"><path d="M3 6h7l2 2h9v11H3z"/></symbol>
      <symbol id="lab-icon-package" viewBox="0 0 24 24"><path d="m4 7 8-4 8 4-8 4zM4 7v10l8 4 8-4V7M12 11v10"/></symbol>
      <symbol id="lab-icon-plus" viewBox="0 0 24 24"><path d="M12 5v14M5 12h14"/></symbol>
      <symbol id="lab-icon-trash" viewBox="0 0 24 24"><path d="M4 7h16M9 7V4h6v3M7 7l1 13h8l1-13M10 11v5m4-5v5"/></symbol>
      <symbol id="lab-icon-close" viewBox="0 0 24 24"><path d="m6 6 12 12M18 6 6 18"/></symbol>
      <symbol id="lab-icon-chevron-right" viewBox="0 0 24 24"><path d="m9 5 7 7-7 7"/></symbol>
      <symbol id="lab-icon-chevron-down" viewBox="0 0 24 24"><path d="m5 9 7 7 7-7"/></symbol>
      <symbol id="lab-icon-arrow-up" viewBox="0 0 24 24"><path d="m6 10 6-6 6 6M12 4v16"/></symbol>
      <symbol id="lab-icon-arrow-down" viewBox="0 0 24 24"><path d="m6 14 6 6 6-6M12 20V4"/></symbol>
      <symbol id="lab-icon-terminal" viewBox="0 0 24 24"><rect x="3" y="4" width="18" height="16" rx="2"/><path d="m7 9 3 3-3 3m6 0h4"/></symbol>
      <symbol id="lab-icon-download" viewBox="0 0 24 24"><path d="M12 3v12m-5-5 5 5 5-5M5 20h14"/></symbol>
      <symbol id="lab-icon-variables" viewBox="0 0 24 24"><path d="M5 5h14M8 5v6M5 11h6M13 11h6M16 11v8M5 19h14"/></symbol>
      <symbol id="lab-icon-pointer" viewBox="0 0 24 24"><path d="M5 3v15l4-4 3 7 3-1-3-7h6z"/></symbol>
      <symbol id="lab-icon-list" viewBox="0 0 24 24"><path d="M9 6h11M9 12h11M9 18h11M4 6h1M4 12h1M4 18h1"/></symbol>
      <symbol id="lab-icon-ubuntu" viewBox="0 0 24 24"><circle cx="12" cy="12" r="4"/><circle cx="12" cy="3.2" r="1.8"/><circle cx="4.4" cy="16.4" r="1.8"/><circle cx="19.6" cy="16.4" r="1.8"/><path d="M10.2 4.8A7.8 7.8 0 0 0 5.8 14m12.4 0a7.8 7.8 0 0 0-4.4-9.2M6.7 17.8a7.8 7.8 0 0 0 10.6 0"/></symbol>
    </svg>`;

  window.installLabIcons = function (app) {
    if (!document.querySelector('.icon-sprite')) {
      document.body.insertAdjacentHTML('afterbegin', symbols);
    }
    app.component('app-icon', {
      props: { name: { type: String, required: true } },
      template: '<svg class="app-icon" aria-hidden="true"><use :href="\'#lab-icon-\' + name"></use></svg>'
    });
  };
})();
