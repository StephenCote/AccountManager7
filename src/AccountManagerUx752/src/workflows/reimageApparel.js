import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { getOrCreateSharingTag } from './reimage.js';
import { formFieldRenderers } from '../components/formFieldRenderers.js';

/**
 * Reimage Apparel workflow — generates mannequin images for apparel items.
 * Calls POST /olio/apparel/{id}/reimage
 */

async function reimageApparel(entity, inst) {
    if (!inst || inst.model.name !== 'olio.apparel') {
        page.toast('error', 'Not an apparel record');
        return;
    }

    let am7sd = am7model._sd;
    let sdModelList = await am7sd.fetchModels();
    let sdEntity = await am7sd.fetchTemplate(true);
    if (!sdEntity) {
        sdEntity = am7model.newPrimitive('olio.sd.config');
    }
    let cinst = am7model.prepareInstance(sdEntity, am7model.forms.sdMannequinConfig || am7model.forms.sdConfig);

    // Quality defaults (lower for testing)
    cinst.api.steps(20);
    cinst.api.refinerSteps(20);
    cinst.entity.style = 'photograph';
    if (cinst.api.hires) cinst.api.hires(false);

    // Load shared apparel config
    let sharedConfig = await am7sd.loadConfig('sharedApparelSD.json');
    if (sharedConfig) am7sd.applyConfig(cinst, sharedConfig);

    let seed = cinst.api.seed ? String(cinst.api.seed()) : '-1';

    /// KI-43: mannequinCreativity deliberately carries no schema default — a default is never null
    /// and would make the server's own measured-best 0.85 unreachable, exactly the trap
    /// denoisingStrength (default 0.75) fell into. am7model.newPrimitive still materializes the
    /// double as 0, and SDUtil.generateMannequinImages treats 0 as "unset" (`cfgDenoise > 0`), so 0
    /// on the wire IS the server default. Display it as such rather than as a literal 0, which would
    /// otherwise promise a generation that returns the bare mannequin. Consequence, accepted: an
    /// explicit 0 can't be distinguished from unset — and 0 creativity means "don't clothe the
    /// mannequin at all", which is not a setting anyone wants.
    const MANNEQUIN_CREATIVITY_SERVER_DEFAULT_UI = 85;
    function mannequinCreativityUi() {
        let v = cinst.entity.mannequinCreativity;
        return (typeof v === 'number' && v > 0) ? Math.round(v * 100) : MANNEQUIN_CREATIVITY_SERVER_DEFAULT_UI;
    }

    function renderContent() {
        return m('div', { class: 'p-4 space-y-3' }, [
            m('div', { class: 'grid grid-cols-2 gap-3' }, [
                m('div', [
                    m('label', { class: 'field-label' }, 'Steps: ' + cinst.api.steps()),
                    formFieldRenderers.renderRange({ value: cinst.api.steps(), min: 1, max: 150, step: 1, label: 'Steps', onInput: function (e) { cinst.api.steps(parseInt(e.target.value) || 20); } })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Refiner Steps: ' + cinst.api.refinerSteps()),
                    formFieldRenderers.renderRange({ value: cinst.api.refinerSteps(), min: 0, max: 150, step: 1, label: 'Refiner Steps', onInput: function (e) { cinst.api.refinerSteps(parseInt(e.target.value) || 20); } })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'CFG: ' + (cinst.api.cfg ? cinst.api.cfg() : 5)),
                    formFieldRenderers.renderRange({
                        value: cinst.api.cfg ? cinst.api.cfg() : 5,
                        min: 1, max: 30, step: 0.5, label: 'CFG',
                        onInput: function (e) { if (cinst.api.cfg) cinst.api.cfg(parseFloat(e.target.value) || 5); }
                    })
                ]),
                /// KI-43: this slider used to write denoisingStrength, which SDUtil.generateMannequinImages
                /// never reads — every mannequin rendered at the hardcoded 0.85 no matter where it sat.
                /// It now drives mannequinCreativity, the field the mannequin img2img pass actually
                /// consumes, through cinst.api.* so the forms' 'range' decorator performs the
                /// 0-100 UI <-> 0-1 wire conversion (writing e.target.value onto cinst.entity bypasses it).
                /// Unset shows the server's own MANNEQUIN_INIT_IMAGE_CREATIVITY (0.85) and stays unset on
                /// the wire, so an untouched slider keeps the measured-best default rather than pinning it.
                m('div', [
                    m('label', { class: 'field-label' }, 'Mannequin Creativity: ' + mannequinCreativityUi()),
                    formFieldRenderers.renderRange({
                        value: String(mannequinCreativityUi()),
                        min: 0, max: 100, step: 5, label: 'Mannequin Creativity',
                        onInput: function (e) {
                            cinst.api.mannequinCreativity(parseInt(e.target.value));
                        }
                    })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Model'),
                    sdModelList.length > 0
                        ? m('select', { class: 'text-field-compact', value: cinst.api.model ? cinst.api.model() : '', onchange: function (e) { if (cinst.api.model) cinst.api.model(e.target.value); } },
                            [m('option', { value: '' }, '-- Select --')].concat(sdModelList.map(function (ml) { return m('option', { value: ml }, ml); })))
                        : m('input', { class: 'text-field-compact', value: cinst.api.model ? cinst.api.model() : '', oninput: function (e) { if (cinst.api.model) cinst.api.model(e.target.value); } })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Refiner Model'),
                    sdModelList.length > 0
                        ? m('select', { class: 'text-field-compact', value: cinst.api.refinerModel ? cinst.api.refinerModel() : '', onchange: function (e) { if (cinst.api.refinerModel) cinst.api.refinerModel(e.target.value); } },
                            [m('option', { value: '' }, '-- Select --')].concat(sdModelList.map(function (ml) { return m('option', { value: ml }, ml); })))
                        : m('input', { class: 'text-field-compact', value: cinst.api.refinerModel ? cinst.api.refinerModel() : '', oninput: function (e) { if (cinst.api.refinerModel) cinst.api.refinerModel(e.target.value); } })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Sampler'),
                    m('select', { class: 'text-field-compact', value: cinst.entity.sampler || 'dpmpp_2m', onchange: function (e) { cinst.entity.sampler = e.target.value; } },
                        ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm'].map(function (s) {
                            return m('option', { value: s }, s);
                        }))
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Scheduler'),
                    m('select', { class: 'text-field-compact', value: cinst.entity.scheduler || 'karras', onchange: function (e) { cinst.entity.scheduler = e.target.value; } },
                        ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal'].map(function (s) {
                            return m('option', { value: s }, s);
                        }))
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Refiner Sampler'),
                    m('select', { class: 'text-field-compact', value: cinst.entity.refinerSampler || 'dpmpp_2m', onchange: function (e) { cinst.entity.refinerSampler = e.target.value; } },
                        ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm'].map(function (s) {
                            return m('option', { value: s }, s);
                        }))
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Refiner Scheduler'),
                    m('select', { class: 'text-field-compact', value: cinst.entity.refinerScheduler || 'karras', onchange: function (e) { cinst.entity.refinerScheduler = e.target.value; } },
                        ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal'].map(function (s) {
                            return m('option', { value: s }, s);
                        }))
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Style'),
                    m('input', { class: 'text-field-compact', value: cinst.entity.style || '', oninput: function (e) { cinst.entity.style = e.target.value; } })
                ]),
                m('div', [
                    m('label', { class: 'field-label' }, 'Seed'),
                    m('div', { style: 'display:flex;gap:4px;' }, [
                        m('input', { class: 'text-field-compact', style: 'flex:1;', type: 'number', value: seed, oninput: function (e) { seed = e.target.value; cinst.api.seed(parseInt(e.target.value) || -1); } }),
                        m('button', { class: 'button', title: 'Random seed', onclick: function () { seed = '-1'; cinst.api.seed(-1); } },
                            m('span', { class: 'material-symbols-outlined md-18' }, 'casino'))
                    ])
                ])
            ]),
            m('div', { class: 'flex items-center gap-2 mt-2' }, [
                m('input', { type: 'checkbox', id: 'hires-cb', checked: cinst.api.hires ? cinst.api.hires() : false, onchange: function (e) { if (cinst.api.hires) cinst.api.hires(e.target.checked); } }),
                m('label', { for: 'hires-cb', class: 'text-sm' }, 'HiRes')
            ]),
            m('div', { class: 'flex items-center gap-2 mt-1' }, [
                m('input', { type: 'checkbox', id: 'shared-cb', checked: cinst.entity.shared || false, onchange: function (e) { cinst.entity.shared = e.target.checked; } }),
                m('label', { for: 'shared-cb', class: 'text-sm' }, 'Save as shared config')
            ])
        ]);
    }

    Dialog.open({
        title: 'Mannequin Images: ' + inst.api.name(),
        size: 'md',
        content: { view: renderContent },
        actions: [
            {
                label: 'Cancel', icon: 'cancel',
                onclick: function () { Dialog.close(); }
            },
            {
                label: 'Load Shared', icon: 'download',
                onclick: async function () {
                    let config = await am7sd.loadConfig('sharedApparelSD.json');
                    if (config) {
                        am7sd.applyConfig(cinst, config);
                        page.toast('success', 'Loaded shared apparel config');
                        m.redraw();
                    } else {
                        page.toast('warn', 'No shared apparel config found');
                    }
                }
            },
            {
                label: 'Generate', icon: 'image', primary: true,
                onclick: async function () {
                    let baseSeed = cinst.api.seed();
                    let hires = cinst.api.hires ? cinst.api.hires() : false;

                    Dialog.close();
                    page.toast('info', 'Creating mannequin images...', -1);

                    try {
                        let imgEntity = Object.assign({}, cinst.entity);
                        imgEntity.seed = baseSeed;
                        imgEntity.hires = hires;

                        let images = await m.request({
                            method: 'POST',
                            url: am7client.base() + '/olio/apparel/' + inst.api.objectId() + '/reimage',
                            body: imgEntity,
                            withCredentials: true
                        });

                        page.clearToast();

                        if (images && images.length > 0) {
                            page.toast('success', 'Created ' + images.length + ' mannequin image(s)');
                            page.clearContextObject(inst.api.objectId());
                            images.forEach(function (img) { if (img.objectId) page.clearContextObject(img.objectId); });

                            if (cinst.entity.style === 'selfie') {
                                let selfieTag = await getOrCreateSharingTag('selfie', 'data.data', images[0]);
                                if (selfieTag) {
                                    for (let img of images) {
                                        await am7client.member('data.tag', selfieTag.objectId, null, 'data.data', img.objectId, true);
                                    }
                                }
                            }

                            if (cinst.entity.shared) {
                                am7sd.saveConfig('sharedApparelSD.json', cinst.entity);
                                cinst.entity.shared = false;
                            }

                            m.redraw();
                        } else {
                            page.toast('error', 'Mannequin imaging failed');
                        }
                    } catch (e) {
                        page.clearToast();
                        page.toast('error', 'Mannequin imaging failed: ' + (e.message || e));
                    }
                }
            }
        ]
    });
}

export { reimageApparel };
export default reimageApparel;
