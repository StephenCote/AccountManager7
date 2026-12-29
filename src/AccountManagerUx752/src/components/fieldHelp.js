/**
 * fieldHelp.js — optional help icon rendered after a form field's label.
 *
 * A form field view opts in with `help: { title, open }`, where `open()` shows the help
 * (usually a dialog). Used by views/object.js (main form) and components/tableListEditor.js
 * (inline row editor), e.g. formDef.js promptSection.condition.
 */
import m from 'mithril';

function fieldHelpIcon(fieldView, name) {
    let help = fieldView && fieldView.help;
    if (!help || typeof help.open !== 'function') return null;
    return m('button', {
        type: 'button',
        class: 'inline-flex align-middle ml-1 text-gray-400 hover:text-blue-600 dark:hover:text-blue-400',
        title: help.title || 'Help',
        'aria-label': help.title || 'Help',
        'data-testid': 'field-help-' + (name || ''),
        onclick: function (e) {
            /// The icon sits inside a <label>: stop the click focusing/toggling the input.
            e.preventDefault();
            e.stopPropagation();
            help.open();
        }
    }, m('span', { class: 'material-symbols-outlined', style: 'font-size:16px' }, 'help'));
}

export { fieldHelpIcon };
