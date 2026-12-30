/**
 * formDef.js — Form definitions for all model types (ESM)
 * Port of Ux7 client/formDef.js
 * Registers am7model.forms.* with ~100+ named form schemas
 *
 * Late-bound globals (wired in main.js):
 *   am7model._client  — replaces global am7client
 *   am7model._page    — replaces global page
 *   am7model._view    — replaces global am7view
 *
 * External dependencies (not yet ported):
 *   am7model._olio    — am7olio.dressUp / am7olio.dressDown in apparel form
 *   am7model._sd      — am7sd.fetchModels for SD model list refresh
 *   am7model._appPath — g_application_path for voice test endpoint
 */
import m from 'mithril';
import { am7model } from './model.js';
import { PageIndexTree } from '../components/pageIndexTree.js';
import * as modelDetect from './modelDetect.js';
import { openPromptTemplateHelp } from '../components/promptTemplateHelp.js';

    /// Forms are keyed by the model's SIMPLE name (model.js prepareInstance: am7model.forms[schema.split(".").pop()],
    /// views/object.js setInst, tableListEditor/tableEntry persist paths) — e.g. auth.group → forms.group — never
    /// by domain. The domain-named seed entries below are a Ux7 leftover with no reader: `message`, `data` and
    /// `policy` are overwritten by the real forms of those simple names further down, and the other seven stay
    /// empty objects. Kept as-is (re-checked 2026-10-07) so no key order changes; do not add forms under them.
    let forms = {
        access: {},
        auth: {},
        common: {},
        crypto: {},
        data: {},
        identity: {},
        message: {},
        olio: {},
        policy: {},
        system: {}
    };

    forms.nameIdType = {
        fields: ["name"]
    };
    forms.attribute = {
        label: "Attribute",
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },

        fields: {
            valueType: {
                layout: "one"
            },
            name: {
                layout: "third"
            },
            value: {
                layout: "third"
            }
        }
    };

    forms.control = {
        label: "Control",
        requiredAttributes: [],
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },

        fields: {
            controlType: {
                layout: "third"
            },
            controlId: {
                layout: "third"
            },
            action: {
                layout: "third"
            }
        }
    };
    forms.controls = {
        label: "Controls",
        format: "table",
        fields: {
            controls: {
                layout: 'half',
                form: forms.control
            }
        }
    };


    forms.requestList = {
        label: "Request",
        requiredAttributes: ["objectId"],
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },

        fields: {
            approvalStatus: {
                layout: "one"
            },
            entitlementType: {
                layout: "one"
            },
            entitlementrel: {
                layout: "third"
            },
            requestorrel: {
                layout: "third"
            }
            /*
            ,
            referencerel : {
                layout : "third"
            }
            */
        }
    };
    forms.requestsList = {
        label: "Requests",
        fields: {
            requests: {
                layout: 'half',
                form: forms.requestList
            }
        }
    };


    forms.request = {
        label: "Requests",
        fields: {
            approvalStatus: {
                layout: "one"
            },
            entitlementType: {
                layout: "one"
            },
            entitlementrel: {
                layout: "third"
            },
            requestorrel: {
                layout: "third"
            }
        },
        forms: ["dateinfo", "attributes"]
    };



    forms.attributes = {
        label: "Attributes",
        format: "table",
        /*requiredAttributes : ["objectId"],*/
        fields: {
            attributes: {
                layout: 'full',
                form: forms.attribute
            }
        }
    };



    forms.ctlattributes = {
        label: "Controls and Attributes",
        /*requiredAttributes : ["objectId"],*/
        fields: {
            attributes: {
                layout: 'half',
                form: forms.attribute
            },
            controls: {
                /*requiredAttributes : ["objectId"],*/
                layout: "half",
                form: forms.control
            }
        }
    };
    forms.reqattributes = {
        label: "Requests and Attributes",
        /*requiredAttributes : ["objectId"],*/
        fields: {
            attributes: {
                layout: 'half',
                form: forms.attribute
            },
            requestsList: {
                requiredAttributes: ["objectId"],
                layout: "half",
                form: forms.requestList
            }
        }
    };



    forms.elementValues = {
        label: "Select Option",
        requiredAttributes: ["elementType"],
        requiredValues: ["SELECT|MULTIPLE_SELECT"],
        referField: true,
        commands: {
            new: {
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },

        fields: {
            name: {
                layout: "third"
            },
            textValue: {
                layout: "third"
            }
        }
    };

    forms.dateinfo = {
        label: "Info",
        fields: {
            uri: {
                layout: "full"
            },
            urn: {
                layout: "third"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            expiryDate: {
                layout: "third"
            }
        }
    };
    /*
    forms.subdateinfo = {
        label : "Info",
        fields : {
            uri : {
                layout : "half"
            },
            objectId : {
                layout : "half"
            },
            createdDate : {
                layout : "third"
            },
            modifiedDate : {
                layout : "third"
            },
            expiryDate : {
                layout : "third"
            }
        }
    };
    */
    forms.messageMeta = {
        label: "Message Meta",
        fields: {
            senderType: {
                layout: "one"
            },
            senderId: {
                layout: "third"
            },
            recipientType: {
                layout: "one"
            },
            recipientId: {
                layout: "third"
            },
            expires: {
                layout: "one"
            },
            uri: {
                layout: "half"
            },
            objectId: {
                layout: "third"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            expiryDate: {
                layout: "third"
            },
            transportType: {
                layout: "one"
            },
            transportId: {
                layout: "third"
            },
            referenceType: {
                layout: "one"
            },
            referenceId: {
                layout: "third"
            }
        }
    };
    forms.message = {
        label: "Message",
        fields: {

            name: {
                layout: "half"
            },
            valueType: {
                layout: "half"
            },
            spoolBucketType: {
                layout: "third"
            },
            spoolBucketName: {
                layout: "third"
            },
            spoolStatus: {
                layout: "third"
            },
            data: {
                layout: "full"
            }
        },
        forms: ["messageMeta"]
    };


    forms.groupdateinfo = {
        label: "Info",
        fields: {
            uri: {
                layout: "full"
            },
            urn: {
                layout: "third"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            expiryDate: {
                layout: "third"
            },
            groupPath: {
                layout: "half"
            }
        }
    };
    forms.groupinfo = {
        label: "Info",
        requiredAttributes: ["objectId"],
        fields: {
            uri: {
                layout: "full"
            },
            urn: {
                layout: "third"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            groupPath: {
                layout: "half"
            }
        }
    }
    forms.lightgroupinfo = {
        label: "Info",
        requiredAttributes: ["objectId"],
        fields: {
            uri: {
                layout: "full"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            groupPath: {
                layout: "third"
            }
        }
    }
    forms.parentinfo = {
        label: "Info",
        fields: {
            uri: {
                layout: "full"
            },
            urn: {
                layout: "third"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            path: {
                layout: "half"
            }
        }
    }
    forms.grouptypeinfo = {
        label: "Info",
        fields: {
            uri: {
                layout: "full"
            },
            /*
            urn : {
                layout : "third"
            },
            */
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            },
            groupPath: {
                layout: "third"
            }
        }
    }

    am7model.models.push(
        {
            name: "executeExt",
            fields: [
                {
                    name: "execute",
                    label: 'Execute',
                    virtual: true,
                    ephemeral: true,
                    type: 'form',
                    function: 'objectExecute',
                    format: 'form'
                }
            ]
        }
    );


    /// TEMPORARY: Move this directly to the form config setting to override the model, versus modifying the model definition
    ///
    am7model.enums.mimeTypeEnumType = ["application/binhex", "application/book", "application/cdf", "application/clariscad", "application/commonground", "application/drafting", "application/envoy", "application/excel", "application/fractals", "application/freeloader", "application/futuresplash", "application/groupwise", "application/hlp", "application/hta", "application/i-deas", "application/inf", "application/json", "application/lha", "application/marc", "application/mbedlet", "application/mcad", "application/mime", "application/mspowerpoint", "application/msword", "application/mswrite", "application/netmc", "application/octet-stream", "application/oda", "application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/pkix-cert", "application/pkix-crl", "application/postscript", "application/ringing-tones", "application/sdp", "application/sea", "application/set", "application/sla", "application/smil", "application/solids", "application/sounder", "application/step", "application/streamingmedia", "application/toolbook", "application/vda", "application/vocaltec-media-desc", "application/vocaltec-media-file", "application/wordperfect", "application/x-aim", "application/x-authorware-bin", "application/x-authorware-map", "application/x-authorware-seg", "application/x-bcpio", "application/x-bsh", "application/x-bzip", "application/x-cdlink", "application/x-chat", "application/x-cocoa", "application/x-compressed", "application/x-conference", "application/x-cpio", "application/x-cpt", "application/x-deepv", "application/x-director", "application/x-dvi", "application/x-elc", "application/x-envoy", "application/x-esrehber", "application/x-excel", "application/x-freelance", "application/x-gsp", "application/x-gss", "application/x-gtar", "application/x-gzip", "application/x-hdf", "application/x-helpfile", "application/x-httpd-imap", "application/x-ima", "application/x-inventor", "application/x-java-class", "application/x-java-commerce", "application/x-javascript", "application/x-koan", "application/x-ksh", "application/x-latex", "application/x-livescreen", "application/x-lotus", "application/x-mif", "application/x-mix-transfer", "application/x-msexcel", "application/x-navi-animation", "application/x-navidoc", "application/x-navimap", "application/x-netcdf", "application/x-newton-compatible-pkg", "application/x-omc", "application/x-omcdatamaker", "application/x-omcregerator", "application/x-pagemaker", "application/x-pcl", "application/x-pixclscript", "application/x-project", "application/x-qpro", "application/x-seelogo", "application/x-shockwave-flash", "application/x-sprite", "application/x-stuffit", "application/x-tar", "application/x-tbook", "application/x-tcl", "application/x-tex", "application/x-texinfo", "application/x-troff", "application/x-troff-man", "application/x-troff-me", "application/x-troff-ms", "application/x-ustar", "application/x-visio", "application/x-wais-source", "application/x-wintalk", "application/x-world", "audio/aiff", "audio/basic", "audio/it", "audio/make", "audio/mid", "audio/midi", "audio/mod", "audio/mpeg", "audio/nspaudio", "audio/tsp-audio", "audio/tsplayer", "audio/voc", "audio/voxware", "audio/wav", "audio/weba", "audio/x-au", "audio/x-gsm", "audio/x-jam", "audio/x-liveaudio", "audio/x-mpequrl", "audio/x-pn-realaudio", "audio/x-pn-realaudio-plugin", "audio/x-psid", "audio/x-realaudio", "audio/x-twinvq", "audio/x-twinvq-plugin", "audio/xm", "chemical/x-pdb", "i-world/i-vrml", "image/bmp", "image/cmu-raster", "image/fif", "image/florian", "image/gif", "image/ief", "image/jpeg", "image/jutvision", "image/naplps", "image/pict", "image/png", "image/tiff", "image/x-dwg", "image/x-icon", "image/x-jg", "image/x-jps", "image/x-niff", "image/x-pcx", "image/x-pict", "image/x-portable-anymap", "image/x-portable-bitmap", "image/x-portable-graymap", "image/x-portable-pixmap", "image/x-quicktime", "image/x-rgb", "image/x-xpixmap", "image/x-xwindowdump", "image/xbm", "image/xpm", "model/iges", "model/vrml", "model/x-pov", "multipart/x-zip", "music/x-karaoke", "paleovu/x-pv", "text/asp", "text/css", "text/csv", "text/html", "text/mcf", "text/pascal", "text/plain", "text/richtext", "text/scriplet", "text/sgml", "text/tab-separated-values", "text/uri-list", "text/webviewhtml", "text/x-asm", "text/x-audiosoft-intra", "text/x-c", "text/x-component", "text/x-fortran", "text/x-h", "text/x-java-source", "text/x-la-asf", "text/x-m", "text/x-pascal", "text/x-script", "text/x-server-parsed-html", "text/x-setext", "text/x-speech", "text/x-uil", "text/x-uuencode", "text/x-vcalendar", "text/xml", "video/animaflex", "video/avi", "video/avs-video", "video/fli", "video/gl", "video/3gpp", "video/mp4", "video/mpeg", "video/quicktime", "video/vdo", "video/vivo", "video/webm", "video/webp", "video/x-amt-demorun", "video/x-amt-showrun", "video/x-dl", "video/x-dv", "video/x-flv", "video/x-isvideo", "video/x-motion-jpeg", "video/x-ms-asf", "video/x-ms-wmv", "video/x-qtc", "video/x-scm", "video/x-sgi-movie", "windows/metafile", "www/mime", "x-conference/x-cooltalk", "x-world/x-vrt", "xgl/drawing", "xgl/movie"];
    //let nameId = am7model.getModel("common.nameId");
    //nameId
    let sysId = am7model.getModel("system.primaryKey");
    sysId.fields.push({
        name: "uri",
        label: 'URI',
        type: 'link',
        virtual: true,
        ephemeral: true,
        format: 'object-link'
    },
        {
            name: am7model.jsonModelKey,
            label: "Model",
            type: "string",
            virtual: true,
            ephemeral: true,
            function: 'getModel'
        }

    );


    let role = am7model.getModel("auth.role");
    role.fields.push({
        name: "members",
        label: 'Members',
        type: 'list',
        baseType: "model",
        baseModel: "$flex",
        function : 'objectMembers',
        promise: true,
        foreignType: "type",
        virtual: true,
        ephemeral: true,
        format: 'table'
    });

    /// KI-1: auth.group has no single participant discriminator (a group can hold USER, ACCOUNT and
    /// PERSON members at once), so instead of auth.role's one `$flex`/foreignType-driven `members`
    /// field it gets one virtual list field per participant model. membership.objectMembers() loads
    /// each via am7client.members(auth.group, id, <baseModel>) and the generic member-list editor
    /// (views/object.js renderMemberListField) adds/removes via am7client.member() with a null
    /// participation field (virtual field → default participation).
    let group = am7model.getModel("auth.group");
    [
        { name: "userMembers", label: "Users", baseModel: "system.user" },
        { name: "accountMembers", label: "Accounts", baseModel: "identity.account" },
        { name: "personMembers", label: "Persons", baseModel: "identity.person" }
    ].forEach(function(gm) {
        group.fields.push({
            name: gm.name,
            label: gm.label,
            type: 'list',
            baseType: "model",
            baseModel: gm.baseModel,
            function: 'objectMembers',
            promise: true,
            virtual: true,
            ephemeral: true,
            format: 'table'
        });
    });

    let dataM = am7model.getModel("data.data");
    dataM.inherits.push("executeExt");
    //dataM.query.push("groupPath");
    let ctf = am7model.getModelField(dataM, "contentType");
    ctf.type = "enum";
    ctf.default = "text/plain";
    ctf.enum = am7model.enums.mimeTypeEnumType;
    ctf.filter = /(^text\/(plain|css|csv|html|xml)$|\/json$|javascript$|^video\/(webm|webp|mpeg|avi|mp4|3gpp)$|^audio\/(wav|mp3|mp4)|^image\/(gif|jpeg|png)|application\/vnd.openxmlformats-officedocument.wordprocessingml.document)/;

    let tagM = am7model.getModel("data.tag");
    let tagf = am7model.getModelField(tagM, "type");
    tagf.type = "enum";
    tagf.default = am7model.enums.modelNames[0];
    tagf.enum = am7model.enums.modelNames.sort();

    // The Embeddings, Summary & PageIndex dialog (workflows/contentIndex.js) as a form command. A fresh
    // object per form so no two forms share (and mutate) one command definition.
    function contentIndexCommand() {
        return { label: 'Embeddings & Index', icon: 'hub', function: 'contentIndex', requiredAttribute: 'objectId' };
    }

    forms.data = {
        label: "Data",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            },
            // Embeddings, Summary & PageIndex (2026-12-28; was "Rebuild Embeddings", 2026-12-23). Chat attach
            // embeds and summarizes only once, so an edited file keeps answering from stale vectors and an
            // old summary until this is run. Same command on data.note (forms.note).
            embeddings: contentIndexCommand()
        },
        query: ["stream", "compressionType", "vaulted", "enciphered"],
        fields: {
            name: {
                label: "Name",
                layout: "half"
            },
            contentType: {
                layout: "one"
            },
            // Phase 13f: vectorize/summarize buttons removed — MCP + memory handles automatically

            /*
            compressionType: {
                layout : "one",
                readOnly: true
            },

            vaulted: {
                layout: "one"
            },
            vaultId: {
                layout: "one"
            },
            */
            description: {
                layout: "full"
            },
            dataBytesStore: {
                layout: "full",
                label: "Data",
                dragAndDrop: true,
                format: "contentType"
            }
        },
        //["name", "description", "createdDate", "modifiedDate", "expiryDate", "mimeType", "dataBytesStore"],
        forms: ["groupdateinfo", "tags", "ctlattributes", "execute", "pageindex"]
    };

    // KI-19: data.groupExport had no formDef.js entry at all, so every field — including the
    // system.primaryKey uri/link field — fell onto a single unstructured default tab instead of
    // being split into a proper Info sub-tab (the pattern every other data.directory model follows).
    forms.groupExport = {
        label: "Export",
        fields: {
            // Not format:"object-link" — that renderer resolves ctx.useEntity/ctx.entity to the
            // *containing* record, not this field's own foreign value, so it produced a link/label
            // pointing back at the groupExport container itself under both fields (found live via
            // e2e/objectLinkFix.spec.js). format:"foreign-summary" reads the field's own value
            // (ctx.defVal) instead, and renders name+link rather than stringifying the object.
            sourceGroup: {
                layout: "half",
                readOnly: true,
                format: "foreign-summary"
            },
            archive: {
                layout: "half",
                readOnly: true,
                format: "foreign-summary"
            },
            itemCount: {
                layout: "third",
                readOnly: true
            },
            generatedDate: {
                layout: "third",
                readOnly: true
            }
        },
        forms: ["groupdateinfo"]
    };

    // PageIndex tab — mirrors the (removed) vectorize button's role, but as its own tab since
    // PageIndex has a tree viewer + query UI rather than a one-shot action. Gated to models that
    // opt in via `pageIndex: true` in modelDef.js (data.data, data.note) by only listing "pageindex"
    // in THEIR forms arrays — same mechanism as any other named sub-form tab.
    forms.pageindex = {
        label: "PageIndex",
        render: function (entity, inst, foreignData, objectPage) {
            return m(PageIndexTree, { entity: entity, inst: inst });
        }
    };


    forms.sdConfig = {
        label: "SD Config",
        fields: {
            description: {
                label: "Description",
                layout: "full",
                format: "print"
            },
            randomSeed: {
                format: "button",
                layout: "one",
                icon: 'casino',
                field: {
                    label: "Random",
                    command: undefined
                }
            },
            seed:{
                label: 'Seed',
                layout: 'one'
            },
            /*
            imageCount: {
                label: 'Count',
                layout: 'one'
            },
            */
            hires: {
                label: 'Hi-Res',
                layout: 'one'
            },
            randomConfig: {
                format: "button",
                layout: "one",
                icon: 'run_circle',
                field: {
                    label: "New Config",
                    command: undefined
                }
            },
            dressUp: {
                format: "button",
                layout: "one",
                icon: 'add',
                field: {
                    label: "Dress Up",
                    command: undefined
                }
            },
            dressDown: {
                format: "button",
                layout: "one",
                icon: 'remove',
                field: {
                    label: "Dress Down",
                    command: undefined
                }
            },
            /*
            blank : {
                layout : "one",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            */
            bodyStyle: {
                label: 'Composition',
                layout: 'third'
            },
            imageAction: {
                label: 'Action',
                layout: 'third'
            },
            imageSetting: {
                label: 'Setting',
                layout: 'third'
            },
            style: {
                layout: 'one',
                label: 'Style',
                field: {
                    type: 'list',
                    limit: ['art', 'movie', 'photograph', 'selfie', 'anime', 'portrait', 'comic', 'digitalArt', 'fashion', 'vintage', 'custom']
                }
            },
            artStyle: {
                label: 'Art Style',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["art"],
            },
            director: {
                label: 'Director',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["movie"],
            },
            photographer: {
                label: 'Photographer',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["photograph|portrait|fashion"],
            },
            selfiePhone: {
                label: 'Phone',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["selfie"],
            },
            selfieAngle: {
                label: 'Angle',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["selfie"],
            },
            selfieLighting: {
                label: 'Lighting',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["selfie"],
            },
            animeStudio: {
                label: 'Studio',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["anime"],
            },
            animeEra: {
                label: 'Era',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["anime"],
            },
            portraitLighting: {
                label: 'Lighting',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["portrait"],
            },
            portraitBackdrop: {
                label: 'Backdrop',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["portrait"],
            },
            comicPublisher: {
                label: 'Publisher',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["comic"],
            },
            comicEra: {
                label: 'Era',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["comic"],
            },
            comicColoring: {
                label: 'Coloring',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["comic"],
            },
            digitalMedium: {
                label: 'Medium',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["digitalArt"],
            },
            digitalSoftware: {
                label: 'Software',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["digitalArt"],
            },
            digitalArtist: {
                label: 'Artist',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["digitalArt"],
            },
            fashionMagazine: {
                label: 'Magazine',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["fashion"],
            },
            fashionDecade: {
                label: 'Decade',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["fashion"],
            },
            vintageDecade: {
                label: 'Decade',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["vintage"],
            },
            vintageProcessing: {
                label: 'Processing',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["vintage"],
            },
            vintageCamera: {
                label: 'Camera',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["vintage"],
            },
            customPrompt: {
                label: 'Custom Style Prompt',
                layout: 'full',
                requiredAttributes: ["style"],
                requiredValues: ["custom"],
            },

            denoisingStrength: {
                label: 'Denoising',
                layout: 'one',
                format: 'range'
            },
            blank2 : {
                layout : "third",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            stillCamera: {
                label: 'Still Camera',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["photograph"],
            },
            lens: {
                label: 'Lens',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["photograph"],
            },
            film: {
                label: 'Film',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["photograph"],
            },
            colorProcess: {
                label: 'Process',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["movie|photograph"],
            },
            movieCamera: {
                label: 'Movie Camera',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["movie"],
            },
            movieFilm: {
                label: 'Movie Film',
                layout: 'one',
                referField: true,
                requiredAttributes: ["style"],
                requiredValues: ["movie"],
            },
            blank3: {
                layout : "half",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            model: {
                layout: 'third',
                label: 'Model',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            steps: {
                label: 'Steps',
                layout: 'one'
            },
            refinerModel: {
                layout: 'third',
                label: 'Refiner Model',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            refinerSteps: {
                label: 'Refiner Steps',
                layout: 'one'
            },
            cfg: {
                label: 'CFG',
                layout: 'half',
                format: 'range'
            },
            refinerCfg: {
                label: 'Refiner CFG',
                layout: 'half',
                format: 'range'

            },
            imageCount:{
                label: "Count",
                layout: "one"
            },
            shared: {
                label: "Use Shared",
                layout: 'one'
            },
            loadShared: {
                format: "button",
                layout: "one",
                icon: 'open_in_new',
                field: {
                    label: "Load Shared",
                    command: undefined
                },
                referField: true,
                requiredAttributes: ["shared"],
                requiredValues: ["true"],
            },
            selectReference: {
                format: "button",
                layout: "one",
                icon: 'image',
                field: {
                    label: "Reference",
                    command: undefined
                }
            },
            createApparelSequence: {
                format: "button",
                layout: "one",
                icon: 'apparel',
                field: {
                    label: "Sequence",
                    command: undefined
                }
            },
            sampler: {
                label: 'Sampler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm']
                }
            },
            scheduler: {
                label: 'Scheduler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal']
                }
            },
            refinerSampler: {
                label: 'Refiner Sampler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm']
                }
            },
            refinerScheduler: {
                label: 'Refiner Scheduler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal']
                }
            },
            loras: {
                label: 'LORAs',
                layout: 'full',
                format: 'loraSelect'
            }

        }
    };

    /// SD config overrides form for cardGame deck builder
    /// Renders core generation parameters via the standard form system.
    forms.sdConfigOverrides = {
        label: "SD Config",
        fields: {
            model: {
                layout: 'third',
                label: 'Model',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            refinerModel: {
                layout: 'third',
                label: 'Refiner',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            style: {
                layout: 'one',
                label: 'Style',
                field: {
                    type: 'list',
                    limit: ['art', 'movie', 'photograph', 'selfie', 'anime', 'portrait', 'comic', 'digitalArt', 'fashion', 'vintage', 'custom']
                }
            },
            cfg: {
                label: 'CFG',
                layout: 'half',
                format: 'range'
            },
            refinerCfg: {
                label: 'Refiner CFG',
                layout: 'half',
                format: 'range'
            },
            steps: {
                label: 'Steps',
                layout: 'half',
                format: 'range'
            },
            refinerSteps: {
                label: 'Refiner Steps',
                layout: 'half',
                format: 'range'
            },
            hires: {
                label: 'Hi-Res',
                layout: 'one'
            },
            width: {
                label: 'Width',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['512', '640', '768', '832', '896', '1024', '1152', '1280', '1536', '2048']
                }
            },
            height: {
                label: 'Height',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['512', '640', '768', '832', '896', '1024', '1152', '1280', '1536', '2048']
                }
            },
            sampler: {
                label: 'Sampler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm']
                }
            },
            scheduler: {
                label: 'Scheduler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal']
                }
            },
            refinerSampler: {
                label: 'Refiner Sampler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['dpmpp_2m', 'dpmpp_2m_sde', 'dpmpp_2s_ancestral', 'dpmpp_3m_sde', 'dpmpp_sde', 'euler', 'euler_ancestral', 'heun', 'lms', 'ddim', 'ddpm', 'dpm_2', 'dpm_2_ancestral', 'dpm_adaptive', 'dpm_fast', 'uni_pc', 'uni_pc_bh2', 'ipndm', 'ipndm_v', 'lcm']
                }
            },
            refinerScheduler: {
                label: 'Refiner Scheduler',
                layout: 'half',
                field: {
                    type: 'list',
                    limit: ['normal', 'karras', 'exponential', 'sgm_uniform', 'simple', 'ddim_uniform', 'beta', 'linear_quadratic', 'kl_optimal']
                }
            },
            denoisingStrength: {
                label: 'Denoising',
                layout: 'one',
                format: 'range'
            },
            bodyStyle: {
                label: 'Composition',
                layout: 'third'
            },
            imageSetting: {
                label: 'Setting',
                layout: 'third'
            },
            imageAction: {
                label: 'Action',
                layout: 'third'
            },
            description: {
                label: 'Prompt',
                layout: 'full',
                format: 'textarea'
            },
            loras: {
                label: 'LORAs',
                layout: 'full',
                format: 'textlist',
                field: {
                    description: 'One LORA per line: loraName:weight'
                }
            }
        }
    };

    /// Simplified form for mannequin/apparel imaging - minimal controls
    forms.sdMannequinConfig = {
        label: "Mannequin Config",
        fields: {
            randomSeed: {
                format: "button",
                layout: "one",
                icon: 'casino',
                field: {
                    label: "Random",
                    command: undefined
                }
            },
            seed:{
                label: 'Seed',
                layout: 'one'
            },
            hires: {
                label: 'Hi-Res',
                layout: 'one'
            },
            model: {
                layout: 'one',
                label: 'Model',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            steps: {
                label: 'Steps',
                layout: 'one'
            },
            refinerModel: {
                layout: 'one',
                label: 'Refiner',
                field: {
                    type: 'list',
                    limit: []  // Populated at runtime by applySdModelLimits() - see the note at the bottom of this file.
                    // Empty is the correct static value: the installed checkpoints are a
                    // property of whichever SD server this deployment points at, not of the UI.
                }
            },
            refinerSteps: {
                label: 'Refiner Steps',
                layout: 'one'
            },
            denoisingStrength: {
                label: 'Denoising',
                layout: 'one',
                format: 'range'
            },
            /// KI-43: SDUtil.generateMannequinImages reads mannequinCreativity, NOT denoisingStrength.
            /// 'range' gives the instance the 0-100 UI <-> 0-1 wire decorator so the slider actually
            /// reaches the field the server consumes.
            mannequinCreativity: {
                label: 'Mannequin Creativity',
                layout: 'one',
                format: 'range'
            },
            shared: {
                label: "Save Shared",
                layout: 'one'
            },
            loadShared: {
                format: "button",
                layout: "one",
                icon: 'open_in_new',
                field: {
                    label: "Load Shared",
                    command: undefined
                },
                referField: true,
                requiredAttributes: ["shared"],
                requiredValues: ["true"],
            }
        }
    };

    am7model.models.push(
        {
            name: "vectorOptions", icon: "polyline", fields: [
                {
                    name: "chunkType",
                    label: "Chunk Type",
                    type: 'string',
                    baseType: "string",
                    default: "word"
                },
                {
                    name: "chunk",
                    label: "Chunk",
                    type: 'int',
                    default: 25
                }
            ]
        }
    );

    forms.vectorOptions = {
        label: "Vector Options",
        fields: {
            chunkType: {
                layout: 'one',
                label: 'Chunk Type',
                field: {
                    type: 'list',
                    limit: ['Sentence', 'Chapter', 'Word']
                }
            },
            chunk: {
                layout: 'one'
            }
        }
    };


    am7model.models.push(
        {
            name: "characterWizard", icon: "person", fields: [
                {
                    name: "firstName",
                    label: "First Name",
                    type: 'string'
                },
                {
                    name: "middleName",
                    label: "Middle Name",
                    type: 'string'
                },
                {
                    name: "lastName",
                    label: "Last Name",
                    type: 'string'
                },
                {
                    name: "gender",
                    label: "Gender",
                    type: 'string',
                    default: "male"
                },
                {
                    name: "age",
                    label: "Age",
                    type: 'int',
                    default: 25
                }
            ]
        }
    );

    forms.characterWizard = {
        label: "Character Wizard",
        fields: {
            gender: {
                layout: 'one',
                field: {
                    label: 'Gender',
                    type: 'list',
                    limit: ['male', 'female', 'random']
                }
            },
            firstName: {
                layout: 'one'
            },
            middleName: {
                layout: 'one'
            },
            lastName: {
                layout: 'one'
            },
            age: {
                layout: 'one'
            }

        }
    };

    am7model.models.push(
        {
            name: "progress", icon: "pending", fields: [
                {
                    name: "label",
                    label: "Label",
                    type: 'string'
                },
                {
                    name: "progress",
                    label: "Progress",
                    type: 'int',
                    minValue: 0,
                    maxValue: 100
                }
            ]
        }
    );

    forms.progress = {
        label: "Progress",
        fields: {
            label: {
                layout: 'third',
                format: 'print'

            },
            progress: {
                layout: 'two-thirds',
                format: 'progress'
            }
        }
    };

    forms.control = {
        label: "Control",
        fields: {
            controlType: {
                layout: "one"
            },
            action: {
                layout: "third"
            },
            referenceType: {
                layout: "one"
            },
            referenceId: {
                layout: "third"
            }
        },
        //["name", "description", "createdDate", "modifiedDate", "expiryDate", "mimeType", "dataBytesStore"],
        forms: ["info"]
    };

    forms.info = {
        label: "Info",
        fields: {
            uri: {
                layout: "full"
            },
            urn: {
                layout: "third"
            },
            objectId: {
                layout: "third"
            },
            organizationPath: {
                layout: "third"
            }
        }
    }

    forms.user = {
        label: "User",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "third"
            },
            type: {
                layout: "third"
            },
            status: {
                layout: "third"
            }
        },
        forms: ["info", "contactinfo", "tags", "reqattributes"]
    };


    forms.person = {
        label: "Person",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            gender: {
                layout: 'one',
                field: {
                    label: 'Gender',
                    type: 'list',
                    limit: ['male', 'female', 'unisex']
                }
            },
            birthDate: {
                layout: "one"
            },
            description: {
                layout: "full"
            },
            title: {
                layout: "third"
            },
            prefix: {
                layout: "third"
            },
            suffix: {
                layout: "third"
            },
            firstName: {
                layout: "third"
            },
            middleName: {
                layout: "third"
            },
            lastName: {
                layout: "third"
            }
        },
        forms: ["contactinfo", "personrel", "groupinfo", "attributes"]
    };

    forms.account = {
        label: "Account",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "third"
            },
            type: {
                layout: "third"
            },
            status: {
                layout: "third"
            }
        },
        forms: ["contactinfo", "groupinfo", "tags", "reqattributes"]
    };

    forms.childlist = {
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addChild',
                properties: {
                    picker: true
                }
            },
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteChild',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "full"
            }
        }
    }

    forms.entitylist2 = {
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addEntity',
                properties: {
                    picker: true
                }
            },
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntity',
                condition: ['select']
            }
        },
        fields: {
            objectId: {
                layout: "full"
            }
        }
    }

    forms.entitylist = {
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addEntity',
                properties: {
                    picker: true
                }
            },
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntity',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "full"
            }
        }
    }

    forms.memberlist = {
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addMember',
                properties: {
                    picker: true
                }
            },
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteMember',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "full"
            }
        }
    }

    forms.memberlist2 = {
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addMember',
                properties: {
                    picker: true
                }
            },
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteMember',
                condition: ['select']
            }
        },
        fields: {
            objectId: {
                layout: "full"
            }
        }
    }

    forms.contactinfo = {
        label: "Contact",
        requiredAttributes: ["objectId"],
        model: true,
        property: "contactInformation",
        fields: {
            contactInformation: {
                layout: "full",
                form: forms.contactInformation
            }
        }
    }


    forms.contactInformation = {
        label: "Contact",
        fields: {
            contacts: {
                layout: 'half',
                format: "table",
                form: forms.entitylist
            },
            addresses: {
                layout: 'half',
                format: "table",
                form: forms.entitylist
            }
        }
    };

    forms.address = {
        label: "Address",
        fields: {
            name: {
                layout: 'two-thirds',
            },
            locationType: {
                layout: 'one'
            },
            preferred: {
                layout: 'one'
            },
            street: {
                layout: 'full'
            },
            street2: {
                layout: 'full'
            },
            city: {
                layout: 'third'
            },
            state: {
                layout: 'third'
            },
            postalCode: {
                layout: 'third'
            },
            country: {
                layout: 'third'
            }



        },
        forms: ["groupinfo", "attributes"]
    };

    forms.contact = {
        label: "Contact",
        fields: {
            name: {
                layout: 'third'
            },
            contactType: {
                layout: 'third'
            },
            locationType: {
                layout: 'third'
            },
            preferred: {
                layout: 'one'
            },
            contactValue: {
                layout: 'fifth'
            },
            description: {
                layout: 'full'
            }
        },
        forms: ["groupinfo", "attributes"]
    };

    forms.personrel = {
        label: "Relations",
        fields: {
            partners: {
                layout: "third",
                form: forms.entitylist
            },
            dependents: {
                layout: "third",
                form: forms.entitylist
            },
            accounts: {
                layout: "third",
                form: forms.entitylist
            }
        }
    };
    forms.role = {
        label: "Role",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            type: {
                layout: "half"
            }
        },
        forms: ["parentinfo", "rolemembers", "attributes"]
    };

    forms.permission = {
        label: "Permission",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            type: {
                layout: "half"
            }
        },
        forms: ["parentinfo", "attributes"]
    };

    forms.event = {
        label: "Event",
        fields: {
            name: {
                layout: "third"
            },
            parent: {
                layout: "third"
            },
            location: {
                layout: "third"
            },
            eventType: {
                layout: "third"
            },
            startDate: {
                layout: "third"
            },
            endDate: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            childEvents: {
                layout: "third",
                form: forms.childlist
            },
            entryTraits: {
                layout: "third",
                form: forms.entitylist
            },
            exitTraits: {
                layout: "third",
                form: forms.entitylist
            }
        },
        forms: ["eventpart", "eventobj", "grouptypeinfo", "attributes"]
    };
    forms.eventpart = {
        label: "Participants",
        requiredAttributes: ["objectId"],
        fields: {
            actors: {
                layout: "one",
                form: forms.entitylist
            },
            orchestrators: {
                layout: "one",
                form: forms.entitylist
            },
            influencers: {
                layout: "one",
                form: forms.entitylist
            },
            observers: {
                layout: "one",
                form: forms.entitylist
            }

        }
    };
    forms.eventobj = {
        label: "Objects",
        requiredAttributes: ["objectId"],
        fields: {
            things: {
                layout: "half",
                form: forms.entitylist
            },
            groups: {
                layout: "half",
                form: forms.entitylist
            }
        }
    };
    forms.location = {
        label: "Location",
        fields: {
            name: {
                layout: "half"
            },
            geographyType: {
                layout: "one"
            },
            latitude: {
                layout: "one"
            },
            longitude: {
                layout: "one"
            },

            classification: {
                layout: "half"
            },
            parent: {
                layout: "half"
            },
            description: {
                layout: "full"
            }
        },
        forms: ["locationrel", "grouptypeinfo", "attributes"]
    };

    /// TEMPORARY: Move this directly to the form config setting to override the model, versus modifying the model definition
    ///
    let parent = am7model.getModel("common.parent");
    parent.fields.push({
        name: "parent",
        label: "Parent",
        type: "string",
        format: "picker",
        pickerType: "self",
        pickerProperty: {
            selected: "id",
            entity: "parentId"
        },
        virtual: true,
        ephemeral: true
    });

    forms.note = {
        label: "Note",
        // Saving a note re-embeds it (ModelService, `vectorize: true`), but its summary and PageIndex are
        // only rebuilt from here.
        commands: {
            embeddings: contentIndexCommand()
        },
        fields: {
            name: {
                layout: "half"
            },
            parent: {
                layout: "half"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            // Phase 13f: vectorize button removed — MCP + memory handles automatically
            text: {
                layout: "full",
                format: "textarea"
            }
        },
        forms: ["grouptypeinfo", "attributes", "pageindex"]
    };
    forms.trait = {
        label: "Trait",
        fields: {
            name: {
                layout: "third"
            },
            traitType: {
                layout: "third"
            },
            alignment: {
                layout: "third",
                field:{
                    label: "Alignment",
                    type: "list",
                    default: "neutral",
                    "limit": ["neutralevil", "lawfulevil", "chaoticevil", "chaoticneutral", "neutral", "lawfulneutral", "chaoticgood", "neutralgood", "lawfulgood"]
                }
            },
            description: {
                layout: "full"
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.tag = {
        label: "Tag",
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addMember',
                properties: {
                    picker: true
                }
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteMember',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            type: {
                layout: "half"
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.tagattributes = {
        label: "Tags and Attributes",
        fields: {
            attributes: {
                layout: 'half',
                form: forms.attribute
            },
            tags: {
                layout: "half",
                form: forms.tag
            }
        }
    };

    forms.locationrel = {
        label: "Relation",
        requiredAttributes: ["objectId"],
        fields: {
            childLocations: {
                layout: "third",
                form: forms.childlist
            },
            borders: {
                layout: "third",
                form: forms.entitylist
            },
            boundaries: {
                layout: "third",
                form: forms.entitylist
            }
        }
    };
    forms.notechildren = {
        label: "Children",
        requiredAttributes: ["objectId"],
        fields: {
            childNotes: {
                layout: "full",
                form: forms.childlist
            }
        }
    };
    forms.eventObject = {
        label: "Events",
        commands: {
            view: {
                label: 'View',
                icon: 'file_open',
                function: 'openEntity',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            schema: {
                layout: "half"
            }
        }
    };
    forms.rolemember = {
        label: "Member",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addMember',
                properties: {
                    picker: true,
                    typeAttribute: 'type'
                }
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteMember',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            schema: {
                layout: "half"
            }
            /*
            roleType: {
                layout : "half"
            }
            */
        }
    };

    forms.rolemembers = {
        label: "Members",
        requiredAttributes: ["objectId"],
        fields: {
            members: {
                layout: 'half',
                form: forms.rolemember
                /*
                field : {
                    label : 'Members',
                    name: "members",
                    virtual : true,
                    ephemeral: true,
                    type : 'list',
                    baseType: "model",
                    baseModel : '$flex',
                    foreignType: "type",
                    function : 'objectMembers',
                    typeAttribute : 'type',
                    foreign : true,
                    format : 'table'
                }
                */
            }
        }
    };

    /// KI-1: per-participant-type member tables for auth.group. Same commands as forms.rolemember but
    /// without `typeAttribute` — each field's baseModel IS the participant model.
    forms.groupmember = {
        label: "Member",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                function: 'addMember',
                properties: {
                    picker: true
                }
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteMember',
                condition: ['select']
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            schema: {
                layout: "half"
            }
        }
    };

    forms.groupmembers = {
        label: "Members",
        requiredAttributes: ["objectId"],
        fields: {
            userMembers: {
                layout: 'full',
                form: forms.groupmember
            },
            accountMembers: {
                layout: 'full',
                form: forms.groupmember
            },
            personMembers: {
                layout: 'full',
                form: forms.groupmember
            }
        }
    };

    forms.eventtags = {
        label: "Events and Tags",
        requiredAttributes: ["objectId"],
        fields: {
            tags: {
                layout: 'one',
                form: forms.tag
            },
            /*
            events : {
                layout : 'one',
                form : forms.eventObject
            },
            */
            actors: {
                layout: 'one',
                form: forms.eventObject
            },
            orchestrators: {
                layout: 'one',
                form: forms.eventObject
            },
            influencers: {
                layout: 'one',
                form: forms.eventObject
            },
            observers: {
                layout: 'one',
                form: forms.eventObject
            }
        }
    };

    forms.tags = {
        label: "Tags",
        requiredAttributes: [],
        format: "table",
        fields: {
            tags: {
                layout: 'full',
                form: forms.tag
            }
        }
    };

    forms.group = {
        label: "Group",
        commands: {
            fact: {
                label: 'Fact',
                icon: 'fact_check',
                function: 'makeFact',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: "half"
            },
            type: {
                layout: "half"
            }
        },
        //["name", "description", "createdDate", "modifiedDate", "expiryDate", "mimeType", "dataBytesStore"],
        forms: ["parentinfo", "groupmembers", "tags", "ctlattributes"]
    };

    forms.form = {
        label: "Form",
        fields: {
            name: {
                layout: "half"
            },
            description: {
                layout: "half"
            },
            isTemplate: {
                layout: "one"
            },
            isGrid: {
                layout: "one",
                requiredAttributes: ["isTemplate"],
                referField: true
            },
            viewTemplate: {
                layout: "third",
                requiredAttributes: ["!isTemplate"],
                referField: true
            },
            template: {
                layout: "third",
                requiredAttributes: ["!isTemplate"],
                referField: true
            },
            childForms: {
                layout: "half",
                form: forms.entitylist
            },
            elements: {
                layout: "half",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.formelement = {
        label: "Form Element",
        fields: {
            name: {
                layout: "half"
            },
            description: {
                layout: "half"
            },
            elementName: {
                layout: "third"
            },
            elementLabel: {
                layout: "third"
            },
            elementType: {
                layout: "third"
            },
            viewTemplate: {
                layout: "half"
            },
            validationRule: {
                layout: "half"
            },
            elementValues: {
                layout: "full",
                form: forms.elementValues,
                requiredAttributes: ["elementType"],
                requiredValues: ["SELECT|MULTIPLE_SELECT"],
                referField: true
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.validationRule = {
        label: "Validation Rule",
        fields: {
            name: {
                layout: "third"
            },
            validationType: {
                layout: "third"
            },
            description: {
                layout: "third"
            },
            isRuleSet: {
                layout: "third"
            },
            allowNull: {
                layout: "third"
            },
            comparison: {
                layout: "third",
                requiredAttributes: ["validationType"],
                referField: true,
                requiredValues: ["BOOLEAN"],
            },
            expression: {
                layout: "third"
            },
            replacementValue: {
                layout: "third",
                requiredAttributes: ["validationType"],
                referField: true,
                requiredValues: ["REPLACEMENT"],
            },
            errorMessage: {
                layout: "third"
            },
            rules: {
                layout: "full",
                form: forms.entitylist,
                requiredAttributes: ["isRuleSet"],
                referField: true
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.policy = {
        label: "Policy Form",
        fields: {
            name: {
                layout: "full"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            expiryDate: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            condition: {
                layout: "third"
            },
            enabled: {
                layout: "one"
            },
            decisionAge: {
                layout: "one"
            },
            order: {
                layout: "one"
            },
            score: {
                layout: "one"
            },
            rules: {
                layout: "full",
                form: forms.entitylist,
                requiredAttributes: [],
                referField: true
            }
        },
        forms: ["grouptypeinfo", "attributes", "evaluate"]
    };

    forms.rule = {
        label: "Rule Form",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            type: {
                layout: "third"
            },
            condition: {
                layout: "third"
            },
            score: {
                layout: "one"
            },
            order: {
                layout: "one"
            },

            rules: {
                layout: "half",
                form: forms.entitylist,
                requiredAttributes: [],
                referField: true
            },

            patterns: {
                layout: "half",
                form: forms.entitylist,
                requiredAttributes: [],
                referField: true
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.pattern = {
        label: "Pattern Form",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            type: {
                layout: "third"
            },
            operation: {
                layout: 'third',
                format: 'picker',
                label: "Operation",
                field: {
                    format: "picker",
                    pickerType: "policy.operation",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "operation"
                    }
                }
            },
            score: {
                layout: "one"
            },
            order: {
                layout: "one"
            },
            fact: {
                layout: 'third',
                format: 'picker',
                label: "Fact",
                field: {
                    format: "picker",
                    pickerType: "policy.fact",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "fact"
                    }
                }
            },
            comparator: {
                layout: "third"
            },
            match: {
                layout: 'third',
                format: 'picker',
                label: "Match",
                field: {
                    format: "picker",
                    pickerType: "policy.fact",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "match"
                    }
                }
            },

        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.fact = {
        label: "Fact Form",
        fields: {
            name: {
                layout: "third"
            },
            type: {
                layout: "third"
            },
            score: {
                layout: "third"
            },

            description: {
                layout: "full"
            },
            factType: {
                layout: "third"
            },
            modelType: {
                layout: "third"
            },
            sourceDataType: {
                layout: "third"
            },
            sourceUrn: {
                layout: "third"
            },
            sourceUrl: {
                layout: "third"
            },
            factData: {
                layout: "third"
            },
            promptConfig: {
                layout: 'third',
                format: 'picker',
                field: {
                format: 'picker',
                pickerType: "olio.llm.promptConfig",
                pickerProperty: {
                    selected: "{object}",
                    entity: "promptConfig"
                },
                label: "Prompt Config"
                }
            },
            chatConfig: {
                layout: 'third',
                format: 'picker',
                field: {
                format: 'picker',
                pickerType: "olio.llm.chatConfig",
                pickerProperty: {
                    selected: "{object}",
                    entity: "chatConfig"
                },
                label: "Chat Config"
                }
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.operation = {
        label: "Operation Form",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            score: {
                layout: "third"
            },
            operationType: {
                layout: "third"
            },
            operationrel: {
                layout: "third"
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };


    forms.function = {
        label: "Fact Form",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            functionType: {
                layout: "third"
            },
            order: {
                layout: "third"
            },
            score: {
                layout: "third"
            },
            sourceurnrel: {
                layout: "half"
            },
            sourceUrl: {
                layout: "half"
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };
    am7model.models.push({ name: "confirmation", fields: [{ name: "textData", type: "string" }] });
    forms.confirmation = {
        label: "Confirm",
        fields: {
            textData: {
                layout: "full"
            }
        }
    };

    am7model.models.push(
        {
            name: "userProfile", icon: "work", fields: [
                {
                    name: "profilePortrait",
                    label: "Portrait",
                    type: "string",
                    format: "picker",
                    pickerType: "data.data",
                    pickerProperty: {
                        selected: "objectId",
                        entity: "profilePortrait",
                        path: "~/Gallery"
                    },
                    virtual: true
                }
            ]
        }
    );
    forms.userProfile = {
        label: "Profile",
        fields: {
            profilePortrait: {
                layout: 'full',
                format: 'picker',
                label: "Portrait",
                field: {
                    format: "picker",
                    pickerType: "data.data",
                    pickerProperty: {
                        selected: "objectId",
                        entity: "profilePortrait",
                        path: "~/Gallery"
                    }
                }
            }
        },
        forms: []
    };


    forms.evaluaterel = {
        label: "Evaluate",
        requiredRoles: ["scriptExecutor"],
        requiredAttributes: ["objectId"],
        commands: {
            exec: {
                label: 'Evaluate',
                icon: 'run_circle',
                function: 'evaluate'
            }
        },
        fields: {
            evaluate: {
                layout: "full"
            }
        }
    };

    forms.evaluate = {
        label: "Evaluate",
        requiredRoles: ["scriptExecutor"],
        requiredAttributes: ["objectId"],
        fields: {
            evaluate: {
                layout: "full",
                form: forms.evaluaterel,
                properties: {
                    prepare: "define"
                }
            }
        }
    };

    forms.executerel = {
        label: "Execute",
        requiredRoles: ["scriptExecutor"],
        requiredAttributes: ["contentType", "objectId"],
        requiredValues: ["application/x-javascript"],
        referField: true,
        commands: {
            exec: {
                label: 'Execute',
                icon: 'run_circle',
                function: 'execute'
            }
        },
        fields: {
            execute: {
                layout: "full"
            }
        }
    };

    forms.execute = {
        label: "Execute",
        requiredRoles: ["scriptExecutor"],
        requiredAttributes: ["contentType", "objectId"],
        requiredValues: ["application/x-javascript"],
        referField: true,
        fields: {
            execute: {
                layout: "full",
                form: forms.executerel
            }
        }
    };


    forms.cost = {
        label: "Cost",
        fields: {
            name: {
                layout: "third"
            },
            currencyType: {
                layout: "third"
            },
            value: {
                layout: "third"
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };

    forms.time = {
        label: "Time",
        fields: {
            name: {
                layout: "third"
            },
            basisType: {
                layout: "third"
            },
            value: {
                layout: "third"
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };

    forms.estimate = {
        label: "Estimate",
        fields: {
            name: {
                layout: "half"
            },
            estimateType: {
                layout: "half"
            },
            description: {
                layout: "full"
            },
            time: {
                layout: "half"
            },
            cost: {
                layout: "half"
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };
    forms.budget = {
        label: "Budget",
        fields: {
            name: {
                layout: "half"
            },
            budgetType: {
                layout: "half"
            },
            description: {
                layout: "full"
            },
            time: {
                layout: "half"
            },
            cost: {
                layout: "half"
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };

    forms.schedule = {
        label: "Schedule",
        fields: {
            name: {
                layout: "third"
            },
            startTime: {
                layout: "third"
            },
            endTime: {
                layout: "third"
            },
            goals: {
                layout: "half",
                form: forms.entitylist
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };
    forms.resource = {
        label: "Resource",
        fields: {
            name: {
                layout: "third"
            },
            resourceType: {
                layout: "third"
            },
            resourceDataId: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            utilization: {
                layout: "third"
            },
            estimate: {
                layout: "third"
            },
            schedule: {
                layout: "third"
            }
        },
        forms: ["groupinfo", "attributes", "ctlattributes"]
    };
    forms.artifact = {
        label: "Artifact",
        fields: {
            name: {
                layout: "third"
            },
            createdDate: {
                layout: "third"
            },
            artifactType: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            artifactDataId: {
                layout: "third"
            },
            previousTransitionId: {
                layout: "third"
            },
            nextTransitionId: {
                layout: "third"
            }

        },
        forms: ["groupinfo", "attributes", "tags"]
    };

    forms.requirement = {
        label: "Requirement",
        fields: {
            name: {
                layout: "third"
            },
            requirementType: {
                layout: "third"
            },
            requirementStatus: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            order: {
                layout: "third"
            },
            note: {
                layout: "third"
            },
            form: {
                layout: "third"
            }
        },
        forms: ["groupinfo", "attributes", "tags"]
    };


    forms.taskrel = {
        label: "Relationships",
        requiredAttributes: ["objectId"],
        fields: {
            childTasks: {
                layout: "third",
                form: forms.childlist
            },
            actualCost: {
                layout: "third",
                form: forms.entitylist
            },
            actualTime: {
                layout: "third",
                form: forms.entitylist
            }
        }
    };

    forms.taskacts = {
        label: "Activities",
        requiredAttributes: ["objectId"],
        fields: {
            requirements: {
                layout: "one",
                form: forms.entitylist
            },
            dependencies: {
                layout: "one",
                form: forms.entitylist
            },
            resources: {
                layout: "one",
                form: forms.entitylist
            },
            artifacts: {
                layout: "one",
                form: forms.entitylist
            },
            notes: {
                layout: "one",
                form: forms.entitylist
            },
            work: {
                layout: "one",
                form: forms.entitylist
            }
        }
    };


    forms.task = {
        label: "Task",
        fields: {
            name: {
                layout: "third"
            },
            parent: {
                layout: "third"
            },
            taskStatus: {
                layout: "one"
            },
            order: {
                layout: "one"
            },
            startDate: {
                layout: "third"
            },
            dueDate: {
                layout: "third"
            },
            completedDate: {
                layout: "third"
            },
            description: {
                layout: "full"
            }
        },
        forms: ["taskrel", "taskacts", "grouptypeinfo", "attributes", "tags"]
    };

    forms.ticket = {
        label: "Task",
        fields: {
            name: {
                layout: "third"
            },
            ticketStatus: {
                layout: "one"
            },
            priority: {
                layout: "one"
            },
            severity: {
                layout: "one"
            },
            description: {
                layout: "full"
            },
            assignedResource: {
                layout: "third"
            },
            estimate: {
                layout: "third"
            },
            actualTime: {
                layout: "one"
            },
            actualCost: {
                layout: "one"
            },
            createdDate: {
                layout: "third"
            },
            modifiedDate: {
                layout: "third"
            },
            dueDate: {
                layout: "third"
            },
            artifacts: {
                layout: "one",
                form: forms.entitylist
            },
            dependencies: {
                layout: "one",
                form: forms.entitylist
            },
            notes: {
                layout: "one",
                form: forms.entitylist
            },
            requiredResources: {
                layout: "third",
                form: forms.entitylist
            },
            forms: {
                layout: "one",
                form: forms.entitylist
            }

        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.model = {
        label: "Model",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            cases: {
                layout: "one",
                form: forms.entitylist
            },
            requirements: {
                layout: "one",
                form: forms.entitylist
            },
            dependencies: {
                layout: "one",
                form: forms.entitylist
            },
            artifacts: {
                layout: "one",
                form: forms.entitylist
            },
            models: {
                layout: "one",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.processstep = {
        label: "Process Step",
        fields: {
            name: {
                layout: "two-thirds"
            },
            order: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            goals: {
                layout: "third",
                form: forms.entitylist
            },
            budgets: {
                layout: "third",
                form: forms.entitylist
            },
            requirements: {
                layout: "third",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.process = {
        label: "Process",
        fields: {
            name: {
                layout: "third"
            },
            order: {
                layout: "third"
            },
            iterates: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            steps: {
                layout: "half",
                form: forms.entitylist
            },
            budgets: {
                layout: "half",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.methodology = {
        label: "Methodology",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            processes: {
                layout: "half",
                form: forms.entitylist
            },
            budgets: {
                layout: "half",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.goal = {
        label: "Goal",
        fields: {
            name: {
                layout: "two-thirds"
            },
            order: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            budget: {
                layout: "third"
            },
            schedule: {
                layout: "third"
            },
            assigned: {
                layout: "third"
            },
            requirements: {
                layout: "third",
                form: forms.entitylist
            },
            dependencies: {
                layout: "third",
                form: forms.entitylist
            },
            cases: {
                layout: "third",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };
    forms.case = {
        label: "Case",
        fields: {
            name: {
                layout: "two-thirds"
            },
            caseType: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            actors: {
                layout: "third",
                form: forms.entitylist
            },
            prerequisites: {
                layout: "third",
                form: forms.entitylist
            },
            sequence: {
                layout: "one",
                form: forms.entitylist
            },
            diagrams: {
                layout: "one",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.module = {
        label: "Module",
        fields: {
            name: {
                layout: "two-thirds"
            },
            moduleType: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            time: {
                layout: "half"
            },
            cost: {
                layout: "half"
            },
            artifacts: {
                layout: "half",
                form: forms.entitylist
            },
            work: {
                layout: "half",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.lifecycle = {
        label: "Lifecycle",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            goals: {
                layout: "one",
                form: forms.entitylist
            },
            schedules: {
                layout: "one",
                form: forms.entitylist
            },
            budgets: {
                layout: "one",
                form: forms.entitylist
            },
            projects: {
                layout: "half",
                form: forms.entitylist
            }

        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.project = {
        label: "Project",
        fields: {
            name: {
                layout: "two-thirds"
            },
            schedule: {
                layout: "third"
            },
            description: {
                layout: "full"
            },
            requirements: {
                layout: "third",
                form: forms.entitylist
            },
            modules: {
                layout: "third",
                form: forms.entitylist
            },
            stages: {
                layout: "third",
                form: forms.entitylist
            }
        },
        forms: ["projectassets", "grouptypeinfo", "attributes", "tags"]
    };

    forms.projectassets = {
        label: "Assets",
        fields: {
            dependencies: {
                layout: "third",
                form: forms.entitylist
            },
            artifacts: {
                layout: "third",
                form: forms.entitylist
            },
            blueprints: {
                layout: "third",
                form: forms.entitylist
            }
        }
    };
    forms.work = {
        label: "Work",
        fields: {
            name: {
                layout: "full"
            },
            description: {
                layout: "full"
            },
            tasks: {
                layout: "third",
                form: forms.entitylist
            },
            resources: {
                layout: "third",
                form: forms.entitylist
            },
            dependencies: {
                layout: "one",
                form: forms.entitylist
            },
            artifacts: {
                layout: "one",
                form: forms.entitylist
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    forms.stage = {
        label: "Stage",
        fields: {
            name: {
                layout: "two-thirds"
            },
            order: {
                layout: "third",
            },
            description: {
                layout: "full"
            },
            schedule: {
                layout: "half"
            },
            methodology: {
                layout: "half"
            },
            work: {
                layout: "half"
            },
            budget: {
                layout: "half"
            }
        },
        forms: ["grouptypeinfo", "attributes", "tags"]
    };

    async function cleanupTestVoice(data){
        am7model._page.toast("info", "Cleaning up test voice data for " + data.objectId);
        await am7model._page.deleteObject(data[am7model.jsonModelKey], data.objectId);
    }

    async function testVoice(object, inst, name) {
        let refId = "Test Voice - " + am7model._page.uid();
        let cnt = inst.api.sampleText() || "Hello, this is a test of the voice synthesis system.";
        let vprops = {"text": cnt, "speed": 1.2, engine: inst.api.engine(), speaker: inst.api.speaker(), speaker_id: inst.api.speakerId()};
        if(inst.api.engine() == "xtts" && inst.api.voiceSample()){
            let sinst = am7model.newInstance("data.data");
            let q = am7model._client.newQuery("data.data");
            q.entity.request = am7model._view.viewFields(sinst);
            q.field("organizationId", am7model._page.user.organizationId);
            q.field("objectId", inst.api.voiceSample().objectId);
            let sdr = await am7model._page.search(q);
            let sd;
            if(sdr && sdr.results && sdr.results.length > 0){
                sd = sdr.results[0];
            }

            if(!sd || !sd.dataBytesStore || sd.dataBytesStore.length == 0){
                am7model._page.toast("error", "No voice sample data found for " + inst.api.voiceSample().objectId);
                return;
            }
            vprops.voice_sample = sd.dataBytesStore;
        }

        // NOTE: am7model._appPath replaces g_application_path
        let d = await m.request({method: 'POST', url: am7model._appPath + "/rest/voice/" + refId, withCredentials: true, body: vprops});
        inst.api.sampleAudio(d);
        if(d){
            am7model._page.toast("success", "Voice synthesis test successful");
            /// If there is already an audio component, then update it:
            let aud = document.querySelector("#sampleAudio");
            if(aud){
                let apath = am7model._appPath + "/media/" + am7model._client.dotPath(am7model._client.currentOrganization) + "/data.data" + d.groupPath + "/" + d.name;
                let amt = d.contentType;
                if (amt.match(/mpeg3$/)) amt = "audio/mpeg";
                aud.src = apath;
            }
            setTimeout(() => {cleanupTestVoice(d);}, 20000);
        }
        else{
            am7model._page.toast("error", "Voice synthesis test failed");
        }
        m.redraw();
    }

    async function pickProfile(object, inst, name) {
        //console.log("~/GalleryHome/Characters/" + inst.api.name());
        //inst.change("portrait");
        //inst.change("profile");
        // " + inst.api.name()
        //console.warn("Need to update profile.portrait after picking, and/or fix the child object property not being updated");
        let n = "";
        let p = object.caller();
        let np = "";
        //console.log(p.getInstance()?.entity?.groupPath);
        if (p && p.getInstance()?.entity?.name) {
            let pe = p.getInstance().entity;
            let gp = "/Gallery";
            let tp = pe.groupPath.substring(0, pe.groupPath.lastIndexOf("/"));

            n = "/" + pe.name;
            np = tp + gp + "/Characters" + n;
        }
        /// "~/GalleryHome/Characters" + n
        //page.components.picker.fieldPicker(inst, inst.formField("portrait")?.field, undefined, undefined, np, function (objectPage, inst, field, useName, data) {
        object.picker(inst.formField("portrait")?.field, undefined, undefined, np, function (objectPage, inst, field, useName, data) {
            if (p && p.getInstance()?.entity?.profile) {
                let od = {id: p.getInstance().entity.profile.id, portrait: {id: data.id}};
                p.getInstance().entity.profile.portrait = data;
                od[am7model.jsonModelKey] = "identity.profile";
                am7model._page.patchObject(od);

            }
        });
    };

      async function pickVoice(object, inst, name) {
        let n = "";
        let p = object.caller();
        let np = "";
        if (p && p.getInstance()?.entity?.name) {
            let pe = p.getInstance().entity;
            let gp = "/Voices";
            let tp = pe.groupPath.substring(0, pe.groupPath.lastIndexOf("/"));
            np = tp + gp;
        }
        console.info(inst.formField("voice"));
        object.picker(inst.formField("voice")?.field, undefined, undefined, np, function (objectPage, inst, field, useName, data) {
            if (p && p.getInstance()?.entity?.profile) {
                let od = {id: p.getInstance().entity.profile.id, voice: {id: data.id}};
                p.getInstance().entity.profile.voice = data;
                od[am7model.jsonModelKey] = "identity.profile";
                am7model._page.patchObject(od);

            }
        });
    };





    async function narrate(object, inst) {
        if (!inst || inst.model.name != "olio.charPerson") {
            am7model._page.toast("warn", "Invalid object instance");
            return;
        }
        am7model._page.toast("info", "Updating narrative ...");
        let x = null;
        try {
            x = await m.request({ method: 'GET', url: am7model._client.base() + "/olio/" + inst.model.name + "/" + inst.api.objectId() + "/narrate", withCredentials: true });
        } catch (e) {
            /// Server may respond with non-2xx + body "null" when narration
            /// can't be generated; m.request rejects with Error("null"). Don't
            /// let that bubble up and kill the wizard flow.
            console.warn("narrate request failed:", e && e.message);
        }
        if (x && x != null) {
            inst.api.narrative(x);
            am7model._page.toast("success", "Updated narrative");
        }
        else{
            am7model._page.toast("error", "Failed to update narrative");
        }
    }

    async function character(name, gender, age, race, profUrl, op){

        let obj = await am7model.forms.commands.rollCharacter(undefined, undefined, gender);
        obj.age = age;
        obj.race = [race];
        if(name && name.length > 0) {
            obj.name = name;
            let nms = name.split(" ");
            if(nms.length){
                obj.firstName = nms[0];
                obj.lastName = nms[nms.length - 1];
                if(nms.length > 2){
                    obj.middleName = nms[1];
                }
                else obj.middleName = null;
            }
            else{
                obj.firstName = name;
                obj.middleName = null;
                obj.lastName = null;
            }
        }

        let char = await createCharacter(obj, profUrl);
        if(!char){
            am7model._page.toast("error", "Character creation failed");
            return null;
        }
        if(op && char.objectId){
            m.route.set("/view/" + char[am7model.jsonModelKey] + "/" + char.objectId);
        }
        return char;

    }

    async function createCharacter(obj, profUrl){
        if(!obj){
            obj = await am7model.forms.commands.rollCharacter();
        }

        let cdir = await am7model._page.makePath("auth.group", "data", "~/Characters");
        let char = await am7model._page.searchFirst("olio.charPerson", cdir.id, obj.name);

        if(char == null){

            let charN = am7model.prepareEntity(obj, "olio.charPerson", true);
            let w = charN.store.apparel[0].wearables;
            for(let i = 0; i < w.length; i++){
                w[i] = am7model.prepareEntity(w[i], "olio.wearable", false);
                w[i].qualities[0] = am7model.prepareEntity(w[i].qualities[0], "olio.quality", false);
            }

            char = await am7model._page.createObject(charN);

            if(char != null){
                char = await am7model._page.searchFirst("olio.charPerson", cdir.id, obj.name);
                if(char == null){
                    console.error("Failed to find character", cdir.id, obj.name);
                    return null;
                }
            }
            else{
                console.error("Failed to create character " + obj.name, char);
                return null;
            }
        }
        if(char == null){
            console.error("Character is null", char);
            return null;
        }
        if(!char.profile.portrait){

            let dir = await am7model._page.makePath("auth.group", "data", "~/Gallery");
            if(!profUrl){
                profUrl = "/media/" + char.gender + "Silhouette.png";
            }
            let datName = profUrl.substring(profUrl.lastIndexOf("/") + 1);
            let img;
            try{
                img = await am7model._page.openObjectByName("data.data", dir.objectId, datName);
            }
            catch(e){
                console.warn(e);
            }
            if(!img){
                img = am7model.newInstance("data.data").entity;
                img.groupPath = dir.path;
                img.name = datName;
                img.contentType = "image/png";
                img.dataBytesStore = await getProfUrl(profUrl);
                img = await am7model._page.createObject(img);
            }

            char.profile.portrait = {id: img.id};
            await am7model._page.patchObject(char.profile);
        }
        let inst = am7model.prepareInstance(char);
        await am7model.forms.commands.narrate(undefined, inst);
        return char;
    }
    async function getProfUrl(url){

        let x;
        try{
            x = await m.request({ method: 'GET', responseType: 'blob', url});
        }
        catch(e){
            console.error("Error loading " + url);
        }
        return new Promise((res, rej) => {
            if(!x){
                rej()
            }
            else{
                var reader = new FileReader();
                reader.onloadend = function() {
                       res(reader.result.split(',', 2)[1]);
                }
                reader.readAsDataURL(x);
            }
        });
    }

    function characterWizard(){

            let entity = am7model.newPrimitive("characterWizard");
            let cfg = {
                label: "Character Wizard",
                entityType: "characterWizard",
                size: 50,
                data: {entity},
                confirm: async function (data) {
                    am7model._page.toast("info", "Generating ...");
                    let o = data.entity;
                    let name = o.firstName;
                    if(o.middleName && o.middleName.length) name += " " + o.middleName;
                    if(o.lastName && o.lastName.length) name += " " + o.lastName;
                    try {
                        await character(name, (o.gender == 'random' ? undefined : o.gender), o.age, "E", undefined, true);
                    } catch (e) {
                        console.error("Character wizard failed:", e);
                        am7model._page.toast("error", "Character generation failed: " + (e && e.message || e));
                    } finally {
                        am7model._page.components.dialog.endDialog();
                    }
                },
                cancel: async function (data) {
                    am7model._page.components.dialog.endDialog();
                }
            };
            am7model._page.components.dialog.setDialog(cfg);


    }

    async function rollCharacter(object, inst, gender) {
        let x = await m.request({ method: 'GET', url: am7model._client.base() + "/olio/roll" + (gender ? "/" + gender : ""), withCredentials: true });
        if (x && x != null) {
            if(object){
                object.mergeEntity(x);
            }
        }
        return x;
    }
    async function getSystemPrompt(object, inst) {
        if (!inst) {
            return;
        }
        let x = await m.request({ method: 'GET', url: am7model._client.base() + "/chat/prompt", withCredentials: true });
        if (x && x != null) {
            object.mergeEntity(x);
        }
    }

    /// Convert a promptConfig record into a structured promptTemplate record
    async function convertToPromptTemplate(objectPage, inst) {
        if (!inst || !inst.entity) return;
        let cfg = inst.entity;
        if (!cfg.objectId) {
            am7model._page.toast("warn", "Save the prompt config before converting", 3000);
            return;
        }
        let sections = [];
        let order = [];
        let priority = 10;
        let mappings = [
            { field: "system", sectionName: "system", role: "system" },
            { field: "systemCensorWarning", sectionName: "systemCensorWarning", role: "system" },
            { field: "systemNlp", sectionName: "systemNlp", role: "system", condition: "useNLP" },
            { field: "systemAnalyze", sectionName: "systemAnalyze", role: "system" },
            { field: "systemNarrate", sectionName: "systemNarrate", role: "system" },
            { field: "systemSDPrompt", sectionName: "systemSDPrompt", role: "system" },
            { field: "malePerspective", sectionName: "malePerspective", role: "system" },
            { field: "femalePerspective", sectionName: "femalePerspective", role: "system" },
            { field: "scene", sectionName: "scene", role: "system" },
            { field: "setting", sectionName: "setting", role: "system" },
            { field: "responseRules", sectionName: "responseRules", role: "system" },
            { field: "revisionRules", sectionName: "revisionRules", role: "system" },
            { field: "clarificationRules", sectionName: "clarificationRules", role: "system" },
            { field: "episodeRule", sectionName: "episodeRule", role: "system" },
            { field: "jailBreak", sectionName: "jailBreak", role: "system", condition: "useJailBreak" },
            { field: "user", sectionName: "userIntro", role: "user" },
            { field: "userReminder", sectionName: "userReminder", role: "user" },
            { field: "userAnalyze", sectionName: "userAnalyze", role: "user" },
            { field: "userCitation", sectionName: "userCitation", role: "user" },
            { field: "userNarrate", sectionName: "userNarrate", role: "user" },
            { field: "userReduce", sectionName: "userReduce", role: "user" },
            { field: "userConsentPrefix", sectionName: "userConsentPrefix", role: "user" },
            { field: "userConsentRating", sectionName: "userConsentRating", role: "user" },
            { field: "userConsentNlp", sectionName: "userConsentNlp", role: "user", condition: "useNLP" },
            { field: "assistant", sectionName: "assistant", role: "assistant" },
            { field: "assistantCensorWarning", sectionName: "assistantCensorWarning", role: "assistant" },
            { field: "assistantNlp", sectionName: "assistantNlp", role: "assistant", condition: "useNLP" },
            { field: "assistantAnalyze", sectionName: "assistantAnalyze", role: "assistant" },
            { field: "assistantNarrate", sectionName: "assistantNarrate", role: "assistant" },
            { field: "assistantReminder", sectionName: "assistantReminder", role: "assistant" }
        ];
        for (let map of mappings) {
            let lines = cfg[map.field];
            if (lines && Array.isArray(lines) && lines.length > 0) {
                let section = {
                    schema: "olio.llm.promptSection",
                    sectionName: map.sectionName,
                    role: map.role,
                    lines: [...lines],
                    priority: priority
                };
                if (map.condition) section.condition = map.condition;
                sections.push(section);
                order.push(map.sectionName);
                priority += 10;
            }
        }
        let template = {
            schema: "olio.llm.promptTemplate",
            name: (cfg.name || "Converted") + " Template",
            description: "Converted from promptConfig: " + (cfg.name || ""),
            role: "system",
            templateVersion: 1,
            sections: sections,
            sectionOrder: order,
            groupPath: cfg.groupPath || "~/Prompt Templates"
        };
        try {
            let result = await new Promise(function(res) {
                am7model._client.create("olio.llm.promptTemplate", template, function(v) { res(v); });
            });
            if (result && result.objectId) {
                am7model._page.toast("success", "Created template: " + template.name, 5000);
            } else {
                am7model._page.toast("error", "Failed to create template", 5000);
            }
        } catch (e) {
            am7model._page.toast("error", "Conversion failed: " + (e.message || e), 5000);
        }
    }

    forms.color = {
        label: "Color",
        fields: {
            name: {
                layout: "third"
            },
            hex: {
                layout: "one",
                format: "color"
            },
            red: {
                layout: "one",
                readOnly: true
            },
            green: {
                layout: "one",
                readOnly: true
            },
            blue: {
                layout: "one",
                readOnly: true
            }


        },
        forms: ["lightgroupinfo"]
    };

    forms.charPerson = {
        label: "Character",
        commands: {
            reimage: {
                label: 'Reimage',
                icon: 'auto_awesome',
                function: 'reimage',
                requiredAttribute: "objectId"
            },
            outfitBuilder: {
                label: 'Outfit Builder',
                icon: 'checkroom',
                function: 'outfitBuilder',
                requiredAttribute: "objectId"
            },
            startGame: {
                label: 'Start Game',
                icon: 'sports_esports',
                function: 'startGameWithCharacter',
                requiredAttribute: "objectId"
            },
            adoptCharacter: {
                label: 'Adopt to World',
                icon: 'person_add',
                function: 'adoptCharacter',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            profile: {
                layout: "one",
                field: {
                    label: "Profile"
                },
                format: "image"
            },
            name: {
                layout: "one"
            },
            firstName: {
                layout: "one"
            },
            middleName: {
                layout: "one"
            },
            lastName: {
                layout: "one"
            },
            gender: {
                layout: 'one',
                field: {
                    label: 'Gender',
                    type: 'list',
                    limit: ['male', 'female', 'unisex']
                }
            },

            eyeColor: {
                layout: 'one',
                format: 'picker',
                label: "Eye Color",
                field: {
                    format: "picker",
                    pickerType: "data.color",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "eyeColor",
                        path: "/Library/Colors"
                    }
                }
            },
            hairColor: {
                layout: 'one',
                format: 'picker',
                label: "Hair Color",
                field: {
                    format: "picker",
                    pickerType: "data.color",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "hairColor",
                        path: "/Library/Colors"
                    }
                }

            },
            hairStyle: {
                layout: 'one'
            },
            birthDate: {
                layout: "one"
            },
            age: {
                layout: "one"
            },
            alignment: {
                layout: "one",
                field:{
                    label: "Alignment",
                    type: "list",
                    default: "neutral",
                    "limit": ["neutralevil", "lawfulevil", "chaoticevil", "chaoticneutral", "neutral", "lawfulneutral", "chaoticgood", "neutralgood", "lawfulgood"]
                }
            },
            bodyType: {
                layout: 'one',
                readOnly: true,
                field: {
                    label: 'Body Type'
                }
            },
            bodyShape: {
                layout: 'one',
                viewProperties: function(inst) {
                    return {
                        onchange: function() { applyBodyShapeFloors(inst); }
                    };
                },
                field: {
                    label: 'Body Shape',
                    type: 'list',
                    limit: ['V_TAPER', 'HOURGLASS', 'RECTANGLE', 'ROUND', 'INVERTED_TRIANGLE', 'PEAR']
                }
            },
            beautyDescription: {
                layout: 'one',
                format: 'beautyPicker',
                field: {
                    label: 'Beauty'
                }
            },
            bmi: {
                layout: 'one',
                readOnly: true,
                field: {
                    label: 'BMI'
                }
            },

            /*
            blank : {
                layout : "full",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            */
            /*
             pickProfile: {
                 format: "button",
                 layout: "one",
                 icon: 'run_circle',
                 requiredAttributes : ["objectId"],
                 field: {
                     label: "Pick Profile",
                     command: pickProfile
                 }
             },
             */
            narrate: {
                format: "button",
                layout: "one",
                icon: 'run_circle',
                requiredAttributes: ["objectId"],
                field: {
                    label: "Narrate",
                    command: narrate
                }
            },
            voice: {
                layout: 'one',
                format: 'voicePicker',
                label: "Voice",
                field: {
                    label: "Voice"
                }
            },
            description: {
                layout: "full",
            },
            trades: {
                layout: "third",
                format: "textlist"
            },
            race: {
                layout: "third",
                format: "textlist"
            },
            /// Free-text name for a custom race. Only meaningful when the race
            /// list contains "O" (RaceEnumType.O = Custom); it substitutes that
            /// element only, unlike otherEthnicity which overrides the whole list.
            raceLabel: {
                layout: "third",
                label: "Custom Race Label"
            },
            ethnicity: {
                layout: "third",
                format: "textlist"
            }
        },
        forms: ["personalityRef", "statisticsRef", "storeRef", "narrativeRef", "groupinfo", "tagattributes"]
    };

    forms.store = {
        label: "Store",
        fields: {
            apparel: {
                layout: 'half',
                format: "table",
                form: forms.memberlist
            },
            items: {
                layout: 'half',
                format: "table",
                form: forms.memberlist
            }
        }
    };

    forms.storeRef = {
        label: "Store",
        model: true,
        property: "store",
        fields: {
            store: {
                layout: "full",
                form: forms.store
            }
        }
    };

    let apparel = am7model.getModel("olio.apparel");
    apparel.fields.push({
        name: "designerRef",
        label: "Designer",
        type: "string",
        format: "picker",
        pickerType: "olio.charPerson",
        pickerProperty: {
            selected: "id",
            entity: "designer"
        },
        virtual: true,
        ephemeral: true
    });
    forms.apparel = {
        label: "Apparel",
        commands: {
            reimage: {
                label: 'Reimage',
                icon: 'auto_awesome',
                function: 'reimageApparel',
                requiredAttribute: "objectId"
            }
        },
        fields: {
            name: {
                layout: 'half'
            },
            type: {
                layout: 'one'
            },
            category: {
                layout: 'one'
            },
            gender: {
                layout: 'one',
                field: {
                    label: 'Gender',
                    type: 'list',
                    limit: ['male', 'female', 'unisex']
                }
            },
            inuse: {
                layout: 'one'
            },
            designerRef: {
                layout: 'one'
            },
            manufacturer: {
                layout: 'one'
            },
            dressUp: {
                format: "button",
                layout: "one",
                icon: 'add',
                field: {
                    label: "Dress Up",
                    command: function(o, i, n) { return am7model._olio.dressUp(o, i, n); }
                }
            },
            dressDown: {
                format: "button",
                layout: "one",
                icon: 'remove',
                field: {
                    label: "Dress Down",
                    command: function(o, i, n) { return am7model._olio.dressDown(o, i, n); }
                }
            },
            description: {
                layout: 'full'
            },
            wearables: {
                layout: 'half',
                format: "table",
                form: forms.entitylist
            },
            gallery: {
                layout: 'half',
                format: 'gallery',

                field: {
                    label: 'Gallery',
                    promise: true,
                    function: 'loadApparelGallery'
                }
            }
        },
        query: ["gallery"],
        forms: ["lightgroupinfo"]
    };

    forms.quality = {
        label: "Quality",
        fields: {
            unit: {
                layout: 'one'
            },
            valueAdjustment: {
                layout: 'one'
            },
            width: {
                layout: 'one'
            },
            height: {
                layout: 'one'
            },
            weight: {
                layout: 'one'
            },
            length: {
                layout: 'one'
            },
            opacity: {
                layout: 'one',
                format: 'range'
            },
            elasticity: {
                layout: 'one',
                format: 'range'
            },
            glossiness: {
                layout: 'one',
                format: 'range'
            },
            viscocity: {
                layout: 'one',
                format: 'range'
            },
            sliminess: {
                layout: 'one',
                format: 'range'
            },
            blank: {
                layout: "one",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            smoothness: {
                layout: 'one',
                format: 'range'
            },
            hardness: {
                layout: 'one',
                format: 'range'
            },
            toughness: {
                layout: 'one',
                format: 'range'
            },
            defensive: {
                layout: 'one',
                format: 'range'
            },
            offensive: {
                layout: 'one',
                format: 'range'
            },
            range: {
                layout: 'one',
                format: 'range'
            },
            waterresistance: {
                layout: 'one',
                format: 'range'
            },
            heatresistance: {
                layout: 'one',
                format: 'range'
            },
            insulation: {
                layout: 'one',
                format: 'range'
            },
            skill: {
                layout: 'one',
                format: 'range'
            }
        },
        forms: ["lightgroupinfo"]
    };

    forms.item = {
        label: "Item",
        fields: {
            name: {
                layout: 'third'
            },
            quality: {
                layout: 'one',
                format: 'range'
            },
            category: {
                layout: 'one'
            },
            type: {
                layout: 'one'
            },
            inuse: {
                layout: 'one'
            },
            qualities: {
                layout: 'half',
                format: 'table',
                form: forms.entitylist2

            }
        },
        forms: ["itemStatisticsRef", "lightgroupinfo"]
    };

    forms.wearable = {
        label: "Wearable",
        fields: {
            name: {
                layout: 'third'
            },
            level: {
                layout: 'third',
                label: "Level",
                field: {
                    type: "list",
                    limit: ["NONE", "INTERNAL", "UNDER", "ON", "BASE", "ACCENT", "SUIT", "GARNITURE", "ACCESSORY", "OVER", "OUTER", "FULL_BODY", "ENCLOSURE", "UNKNOWN"],
                    default: "BASE"
                }
            },
            gender: {
                layout: 'third',
                field: {
                    label: 'Gender',
                    type: 'list',
                    limit: ['male', 'female', 'unisex']
                }
            },
            category: {
                layout: 'one',
                label: "Category",
                field: {
                    default: "clothing"
                }
            },
            fabric: {
                label: "Fabric",
                layout: 'one'
            },
            color: {
                layout: 'third',
                format: 'picker',
                label: "Color",
                field: {
                    format: "picker",
                    pickerType: "data.color",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "color",
                        path: "/Library/Colors"
                    }
                }
            },
            pattern: {
                layout: 'one',
                format: 'picker',
                label: "Pattern",
                field: {
                    format: "picker",
                    pickerType: "data.data",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "pattern",
                        // data.data has no type → library mapping (am7model.system.library), so the
                        // shared library button needs the path explicitly, as color does above.
                        path: "/Library/Patterns"
                    }
                }
            },

            inuse: {
                layout: 'one'
            },
            qualities: {
                layout: 'half',
                format: 'table',
                autocreate: true,
                form: forms.entitylist2
            },
            location: {
                layout: "half",
                format: "textlist"
            }


        },
        forms: ["lightgroupinfo"]
    };
    forms.itemStatistics = {
        label: "Statistics",
        fields: {
            damage: {
                layout: 'one',
                format: 'range'
            },
            protection: {
                layout: 'one',
                format: 'range'
            },
            range: {
                layout: 'one',
                format: 'range'
            }
        }
    };

    forms.itemStatisticsRef = {
        label: "Statistics",
        model: true,
        property: "statistics",
        fields: {
            statistics: {
                layout: "full",
                form: forms.itemStatistics
            }
        }
    };

    forms.statistics = {
        label: "Statistics",
        fields: {
            physicalStrength: {
                layout: 'one',
                format: 'range'
            },
            physicalEndurance: {
                layout: 'one',
                format: 'range'
            },
            manualDexterity: {
                layout: 'one',
                format: 'range'
            },
            agility: {
                layout: 'one',
                format: 'range'
            },
            speed: {
                layout: 'one',
                format: 'range'
            },
            mentalStrength: {
                layout: 'one',
                format: 'range'
            },
            mentalEndurance: {
                layout: 'one',
                format: 'range'
            },
            intelligence: {
                layout: 'one',
                format: 'range'
            },
            wisdom: {
                layout: 'one',
                format: 'range'
            },
            perception: {
                layout: 'one',
                format: 'range'
            },
            creativity: {
                layout: 'one',
                format: 'range'
            },
            spirituality: {
                layout: 'one',
                format: 'range'
            },
            charisma: {
                layout: 'one',
                format: 'range'
            },
            luck: {
                layout: 'one',
                format: 'range'
            },
            magic: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            science: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            willpower: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            reaction: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            save: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            health: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            maximumHealth: {
                layout: 'one',
                format: 'range',
                readOnly: true
            },
            height: {
                layout: 'one',
                format: 'heightFeetInches',
                field: {
                    label: 'Height'
                }
            },
            weight: {
                layout: 'one',
                readOnly: true,
                field: {
                    label: 'Weight'
                }
            }

        }
    };

    forms.statisticsRef = {
        label: "Statistics",
        model: true,
        property: "statistics",
        fields: {
            statistics: {
                layout: "full",
                form: forms.statistics
            }
        }
    };

    forms.profile = {
        label: "Profile",
        fields: {
            voice: {
                layout: 'one',
                format: 'picker',
                label: "Voice",
                field: {
                    readOnly: false,
                    requiredAttributes: [],
                    pickerType: "identity.voice",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "voice",
                        path: "~/Voices"
                    }
                }
            }
        }
    };

    forms.personality = {
        label: "Personality",
        fields: {
            openness: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            conscientiousness: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            extraversion: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            agreeableness: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            neuroticism: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            blank: {
                layout: "one",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            machiavellianism: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            narcissism: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            psychopathy: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            sadism: {
                layout: 'one',
                format: 'range',
                skipValidation: true
            },
            sloanKey: {
                layout: 'one',
                readOnly: true
            },
            sloanCardinal: {
                layout: 'one',
                readOnly: true

            },
            mbtiKey: {
                layout: 'one',
                readOnly: true
            },
            darkTetradKey: {
                layout: 'one',
                readOnly: true
            }
        }
    };

    forms.narrative = {
        label: "Narrative",
        fields: {
            objectId: {
                layout: 'full',
                label: "Object Id",
                readOnly: true
            },
            physicalDescription: {
                layout: 'full',
                label: "Description",
                format: 'print'
            },
            statisticsDescription: {
                layout: 'full',
                label: "Statistics",
                format: 'print'
            },
            outfitDescription: {
                layout: 'full',
                label: "Current Outfit",
                format: 'print'
            },
            armamentDescription: {
                layout: 'full',
                label: "Armament",
                format: 'print'
            },
            alignmentDescription: {
                layout: 'full',
                label: "Alignment",
                format: 'print'
            },
            darkTetradDescription: {
                layout: 'full',
                label: "Dark Tetrad",
                format: 'print'
            },
            sloanDescription: {
                layout: 'full',
                label: "Sloan",
                format: 'print'
            },
            mbtiDescription: {
                layout: 'full',
                label: "Meyers-Briggs",
                format: 'print'
            },
            sdPrompt: {
                layout: 'full',
                label: "SD Prompt",
                format: 'print'
            },
            sdNegativePrompt: {
                layout: 'full',
                label: "SD Negative Prompt",
                format: 'print'
            }
        }
    };

    forms.profileRef = {
        label: "Profile",
        model: true,
        property: "profile",
        fields: {
            profile: {
                layout: "full",
                form: forms.profile
            }
        }
    };

    forms.personalityRef = {
        label: "Personality",
        model: true,
        property: "personality",
        fields: {
            personality: {
                layout: "full",
                form: forms.personality
            }
        }
    };

    forms.narrativeRef = {
        label: "Narrative",
        model: true,
        property: "narrative",
        fields: {
            narrative: {
                layout: "full",
                form: forms.narrative
            }
        }
    };

    /// Client-side narrowing of olio.llm.promptRaceConfig.raceType (re-checked 2026-10-07; not a migration WIP).
    /// The backend field is the full RaceEnumType (A..E humans, L/R/M/S/U/V/W/X/Y/Z, O=Custom; default "E"), but a
    /// promptConfig "races" row only means anything for the non-human codes that PromptUtil.buildRaceReplacements
    /// substitutes into ${system.race}/${user.race} (it matches L S V R W X Y Z O). So the picker is narrowed here,
    /// on the shared model definition, to the letter codes a prompt author should write for; the form field below
    /// narrows it again (without "M"). Both lists omit "V" (Vampire) and "O" (Custom) that the backend does match —
    /// a product call, not a bug being tracked here. Rows are embedded in promptConfig.races (non-foreign list), so
    /// tableListEditor.persistEntry saves them with the parent; no per-row create/patch is involved.
    let prc = am7model.getModel("olio.llm.promptRaceConfig");
    let prcr = am7model.getModelField(prc, "raceType");
    prcr.type = "list";
    prcr.limit = ["L", "W", "X", "Y", "Z", "R", "S", "M"];
    forms.promptRaceConfig = {
        label: "Race",
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            }

        },

        fields: {
            raceType: {
                layout: "third",
                field: {
                    type: "list",
                    label: "Race",
                    limit: ["L", "W", "X", "Y", "Z", "R", "S"]
                }
            },
            race: {
                layout: "two-thirds",
                format: "textlist"
            }
        }
    };

    forms.promptConfig = {
        label: "Prompt",
        fields: {
            name: {
                layout: "one",
                dragAndDrop: true
            },
            systemPrompt: {
                format: "button",
                layout: "one",
                icon: 'run_circle',
                requiredAttributes: ["!objectId"],
                field: {
                    label: "Load Default",
                    command: getSystemPrompt
                }
            },
            convertBtn: {
                format: "button",
                layout: "one",
                icon: 'transform',
                requiredAttributes: ["objectId"],
                field: {
                    label: "Convert to Template",
                    command: convertToPromptTemplate
                }
            },
            blank: {
                layout: "one",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            setting: {
                layout: "full",
                format: "textlist"
            },
            scene: {
                layout: "full",
                format: "textlist"
            },
            races: {
                format: "table",
                layout: "full",
                form: forms.promptRaceConfig
            }
        },
        forms: ["systemPromptConfig", "assistantPromptConfig", "userPromptConfig", "groupinfo", "attributes"]
    };
    forms.systemPromptConfig = {
        label: "System Prompt",
        fields: {
            system: {
                layout: "full",
                format: "textlist"
            },
            systemCensorWarning: {
                layout: "full",
                format: "textlist"
            },
            systemNlp: {
                layout: "full",
                format: "textlist"
            },
            systemAnalyze: {
                layout: "full",
                format: "textlist"
            },
            malePerspective: {
                layout: "full",
                format: "textlist"
            },
            femalePerspective: {
                layout: "full",
                format: "textlist"
            },
            episodeRule: {
                layout: "full",
                format: "textlist"
            }
        },
        forms: []
    };
    forms.assistantPromptConfig = {
        label: "Assistant Prompt",
        fields: {
            assistant: {
                layout: "full",
                format: "textlist"
            },
            assistantCensorWarning: {
                layout: "full",
                format: "textlist"
            },
            assistantNlp: {
                layout: "full",
                format: "textlist"
            },
            assistantAnalyze: {
                layout: "full",
                format: "textlist"
            },
            assistantReminder: {
                layout: "full",
                format: "textlist"
            }
        },
        forms: []
    };

    forms.userPromptConfig = {
        label: "User Prompt",
        fields: {
            user: {
                layout: "full",
                format: "textlist"
            },
            userConsentPrefix: {
                layout: "full",
                format: "textlist"
            },
            userConsentRating: {
                layout: "full",
                format: "textlist"
            },
            userConsentNlp: {
                layout: "full",
                format: "textlist"
            },
            userAnalyze: {
                layout: "full",
                format: "textlist"
            },
            userReminder: {
                layout: "full",
                format: "textlist"
            },
            userCitation: {
                layout: "full",
                format: "textlist"
            }
        },
        forms: []
    };

    /// Prompt Template (structured section-based format) formdefs
    forms.promptSection = {
        label: "Section",
        format: "table",
        /// tableListEditor opt-ins (2026-12-26): expand any section to read/copy all its fields without
        /// editing, and open several section editors at once (Edit all / Save all / Cancel all).
        expandAll: true,
        multiEdit: true,
        commands: {
            new: { label: 'New', icon: 'add', altIcon: 'check', altCondition: ['edit'], function: 'newEntry', altFunction: 'checkEntry' },
            edit: { label: 'Edit', icon: 'edit', function: 'editEntry', condition: ['select'] },
            cancel: { label: 'Cancel', icon: 'cancel', function: 'cancelEntry', condition: ['select', 'edit'] },
            delete: { label: 'Delete', icon: 'delete_outline', function: 'deleteEntry', condition: ['select'] }
        },
        fields: {
            sectionName: { layout: "third", label: "Name" },
            role: {
                layout: "third",
                field: {
                    type: "list",
                    label: "Role",
                    limit: ["system", "user", "assistant"]
                }
            },
            priority: { layout: "third" },
            condition: {
                layout: "full", label: "Condition (e.g. useNLP, memoryBudget, episodes.size>0)",
                help: { title: "Condition syntax and fields", open: function() { openPromptTemplateHelp("conditions"); } }
            },
            lines: {
                layout: "full", format: "textlist",
                help: { title: "Supported tokens", open: function() { openPromptTemplateHelp("tokens"); } }
            }
        }
    };
    forms.promptTemplate = {
        label: "Prompt Template",
        fields: {
            name: { layout: "one", dragAndDrop: true },
            description: { layout: "full", format: "textarea" },
            role: {
                layout: "third",
                field: {
                    type: "list",
                    label: "Default Role",
                    limit: ["system", "user", "assistant"]
                }
            },
            extends: { layout: "third", label: "Extends (parent template name)" },
            templateVersion: { layout: "third", label: "Version" },
            sectionOrder: { layout: "full", format: "textlist", label: "Section Order" },
            sections: {
                format: "table", layout: "full", form: forms.promptSection,
                help: { title: "Prompt template reference: conditions and tokens", open: function() { openPromptTemplateHelp("conditions"); } }
            }
        },
        forms: ["groupinfo", "attributes"]
    };

    /// Options presets for the chatOptions balancer — mirrored 1:1 by the Objects7 templates in
    /// olio/llm/templates/chatConfig.*.json; change both together. typical_p is deliberately absent:
    /// ChatUtil.applyChatOptions never emits it (Ollama removed the parameter and 400s on it).
    let chatOptionsPresets = {
        "General Chat": {
            desc: "Conversational — moderate creativity with memory support",
            temperature: 0.8, top_p: 0.9, top_k: 50,
            min_p: 0.05,
            repeat_penalty: 1.15, repeat_last_n: 64,
            frequency_penalty: 0.3, presence_penalty: 0.1,
            max_tokens: 4096, num_ctx: 16384, seed: 0
        },
        "RPG / Creative": {
            desc: "Broad vocabulary and variety for narrative and roleplay",
            temperature: 0.8, top_p: 0.95, top_k: 60,
            min_p: 0.05,
            repeat_penalty: 1.1, repeat_last_n: 100,
            frequency_penalty: 0.2, presence_penalty: 0.3,
            max_tokens: 16384, num_ctx: 131072, seed: 0
        },
        "Behavioral": {
            desc: "Balanced precision and nuance for psychological analysis",
            temperature: 0.5, top_p: 0.9, top_k: 50,
            min_p: 0.1,
            repeat_penalty: 1.2, repeat_last_n: 64,
            frequency_penalty: 0.3, presence_penalty: 0.2,
            max_tokens: 4096, num_ctx: 32768, seed: 0
        },
        "Content Analysis": {
            desc: "Precise and focused for analytical work",
            temperature: 0.3, top_p: 0.8, top_k: 40,
            min_p: 0.15,
            repeat_penalty: 1.3, repeat_last_n: 64,
            frequency_penalty: 0.3, presence_penalty: 0.2,
            max_tokens: 8192, num_ctx: 65536, seed: 0
        },
        "Coding": {
            desc: "Focused code generation — low repeat penalty for natural code patterns",
            temperature: 0.3, top_p: 0.85, top_k: 40,
            min_p: 0.15,
            repeat_penalty: 1.05, repeat_last_n: 32,
            frequency_penalty: 0.0, presence_penalty: 0.0,
            max_tokens: 8192, num_ctx: 65536, seed: 0
        },
        "Technical Eval": {
            desc: "Most deterministic — reproducible, consistent technical output",
            temperature: 0.2, top_p: 0.75, top_k: 30,
            min_p: 0.2,
            repeat_penalty: 1.0, repeat_last_n: 32,
            frequency_penalty: 0.0, presence_penalty: 0.0,
            max_tokens: 8192, num_ctx: 65536, seed: 42
        }
    };


    /// Memory settings of the same templates (extractMemories / memoryExtractionEvery / memoryBudget live on
    /// the chatConfig, not chatOptions, so they are kept out of chatOptionsPresets, which mirrors only the
    /// options block). Applying a preset whose template enables memory turns memory ON for the parent chat
    /// config; it never turns memory off, and it fills cadence/budget only where they are unset (<= 0) so a
    /// tuned value survives. Asserted against the templates by chatOptionsPresets.test.js.
    let chatOptionsPresetMemory = {
        "General Chat": { extractMemories: true, memoryExtractionEvery: 5, memoryBudget: 500 },
        "RPG / Creative": { extractMemories: true, memoryExtractionEvery: 5, memoryBudget: 800 },
        "Behavioral": { extractMemories: true, memoryExtractionEvery: 3, memoryBudget: 1000 },
        "Content Analysis": { extractMemories: false, memoryExtractionEvery: 0, memoryBudget: 0 },
        "Coding": { extractMemories: true, memoryExtractionEvery: 5, memoryBudget: 300 },
        "Technical Eval": { extractMemories: false, memoryExtractionEvery: 0, memoryBudget: 0 }
    };

    /// Returns the chatConfig field names changed (empty when the preset does not enable memory or the
    /// parent is not a chatConfig instance).
    function applyPresetMemory(parentInst, presetName) {
        let mem = chatOptionsPresetMemory[presetName];
        let changed = [];
        if (!mem || !mem.extractMemories || !parentInst || !parentInst.entity) return changed;
        let schema = (parentInst.model && parentInst.model.name) || parentInst.entity[am7model.jsonModelKey];
        if (schema !== "olio.llm.chatConfig") return changed;
        let e = parentInst.entity;
        function set(k, v) {
            e[k] = v;
            if (typeof parentInst.change === "function") parentInst.change(k);
            changed.push(k);
        }
        if (e.extractMemories !== true) set("extractMemories", true);
        if (!(Number(e.memoryExtractionEvery) > 0)) set("memoryExtractionEvery", mem.memoryExtractionEvery);
        if (!(Number(e.memoryBudget) > 0)) set("memoryBudget", mem.memoryBudget);
        return changed;
    }

    /// Resolve the Dialog component (lazily importing dialogCore the first time) and hand it to fn.
    function withDialog(fn) {
        let { Dialog } = am7model._dialogCore || {};
        if (!Dialog) {
            try { Dialog = am7model._page.Dialog || window.am7Dialog; } catch(e) {}
        }
        if (Dialog) { fn(Dialog); return; }
        import('../components/dialogCore.js').then(function(mod) {
            am7model._dialogCore = mod;
            fn(mod.Dialog);
        });
    }

    /// Option values as the chatOptions form shows them (for change lists and "keep the current answer budget").
    function currentOptions(inst) {
        let e = (inst && inst.entity) || {};
        let out = {};
        modelDetect.OPTION_KEYS.forEach(function(k) { if (e[k] !== undefined) out[k] = e[k]; });
        return out;
    }

    function modelStatusLine(state) {
        let caps = state.caps;
        let cls = "text-xs " + (caps && caps.detected ? "text-gray-600 dark:text-gray-300" : "text-gray-400");
        let text = state.busy ? "Detecting model…" : (caps ? modelDetect.describeModel(caps) : "");
        if (!text) return null;
        return m("div", { class: cls, "data-testid": "model-detect-status" }, [
            m("span", { class: "material-symbols-outlined align-middle mr-1", style: "font-size:16px" }, caps && caps.detected ? "memory" : "info"),
            text
        ]);
    }

    /// Detect from Model: ask the connection about the config's model, show what was found and exactly what would
    /// change (the model's own sampling + its full window, the answer budget fitted to it), apply on confirm.
    function showDetectDialog(Dlg, inst) {
        let cfg = modelDetect.parentChatConfig(inst);
        let state = { busy: true, caps: null };
        let pending = null;
        modelDetect.detectModel(cfg).then(function(caps) {
            state.busy = false;
            state.caps = caps;
            pending = modelDetect.modelDefaults(caps, currentOptions(inst));
            m.redraw();
        });
        Dlg.open({
            title: 'Detect from Model',
            size: 'md',
            content: {
                view: function() {
                    let changes = pending ? modelDetect.changesFor(currentOptions(inst), pending) : [];
                    return m("div", { class: "p-2 space-y-3", "data-testid": "model-detect-dialog" }, [
                        modelStatusLine(state),
                        state.busy || !state.caps || !state.caps.detected ? null :
                            (changes.length ? m("table", { class: "w-full max-w-sm text-xs", "data-testid": "model-detect-changes" }, [
                                m("tr", { class: "text-gray-500" }, [m("th", { class: "text-left" }, "Option"), m("th", { class: "text-right" }, "Now"), m("th", { class: "text-right" }, "Model")]),
                                changes.map(function(c) {
                                    return m("tr", { "data-option": c[0] }, [m("td", c[0]), m("td", { class: "text-right" }, c[1] === undefined ? "—" : String(c[1])), m("td", { class: "text-right font-medium" }, String(c[2]))]);
                                })
                            ]) : m("div", { class: "text-xs text-gray-500" }, "These options already match the model.")),
                        m("div", { class: "text-xs text-gray-400" },
                            "The model's window caps the context; the presets still choose the style and are fitted to it when applied.")
                    ]);
                }
            },
            actions: {
                view: function() {
                    let changes = pending ? modelDetect.changesFor(currentOptions(inst), pending) : [];
                    return [
                        { label: 'Cancel', onclick: function() { Dlg.close(); } },
                        { label: 'Apply', icon: 'check', primary: true, disabled: !changes.length,
                          attrs: { "data-testid": "model-detect-apply" },
                          onclick: function() {
                            Dlg.close();
                            modelDetect.applyToInstance(inst, pending);
                            am7model._page.toast("info", "Applied model defaults: " + state.caps.model, 3000);
                            m.redraw();
                          } }
                    ];
                }
            }
        });
    }

    /// LLM Chat Options Presets. When the owning chat config has a connection and model, the model is detected as the
    /// dialog opens: "Model defaults" is offered first and every preset is fitted to the model's window (shown as
    /// "ctx 40960 (preset 131072)") before it is applied. Without a detect the presets apply as written.
    function showPresetDialog(Dlg, inst) {
        let cfg = modelDetect.parentChatConfig(inst);
        let canDetect = cfg && !modelDetect.detectRequestBody(cfg).error;
        let state = { busy: !!canDetect, caps: null };
        if (canDetect) {
            modelDetect.detectModel(cfg).then(function(caps) { state.busy = false; state.caps = caps; m.redraw(); });
        }
        function apply(label, values, presetName) {
            Dlg.close();
            modelDetect.applyToInstance(inst, values);
            /// inst is the chatOptions sub-instance; parentInst (views/object.js) is the chatConfig. A memory-enabled
            /// preset turns memory on there (never off).
            let memChanged = presetName ? applyPresetMemory(inst.parentInst, presetName) : [];
            am7model._page.toast("info", "Applied preset: " + label + (memChanged.length ? " (memory extraction enabled)" : ""), 3000);
            m.redraw();
        }
        function card(name, desc, values, raw, testid, onclick) {
            let ctx = values.num_ctx;
            let ctxText = "ctx=" + ctx + (raw && raw.num_ctx !== ctx ? " (preset " + raw.num_ctx + ")" : "");
            return m("div", {
                class: "p-3 cursor-pointer rounded border border-gray-300 dark:border-gray-600 hover:bg-gray-100 dark:hover:bg-gray-700",
                "data-testid": testid,
                onclick: onclick
            }, [
                m("div", { class: "font-medium text-sm" }, name),
                m("div", { class: "text-xs text-gray-500" }, desc),
                m("div", { class: "text-xs text-gray-400 mt-1" },
                    ["temp=" + values.temperature, "top_p=" + values.top_p, "top_k=" + values.top_k,
                     "repeat=" + values.repeat_penalty, ctxText, "max=" + values.max_tokens]
                        .filter(function(s) { return !/=undefined/.test(s); }).join(" "))
            ]);
        }
        Dlg.open({
            title: 'LLM Chat Options Presets',
            size: 'md',
            content: {
                view: function() {
                    let caps = state.caps;
                    let cards = [];
                    let md = modelDetect.modelDefaults(caps, currentOptions(inst));
                    if (md) {
                        cards.push(card("Model defaults (" + caps.model + ")",
                            "The model's own sampling settings and its full context window",
                            Object.assign({}, currentOptions(inst), md), null, "preset-model-defaults",
                            function() { apply("Model defaults", md, null); }));
                    }
                    Object.keys(chatOptionsPresets).forEach(function(name) {
                        let p = presetValues(chatOptionsPresets[name]);
                        let fitted = modelDetect.clampToModel(p, caps);
                        cards.push(card(name, chatOptionsPresets[name].desc, fitted, p, "preset-" + name.replace(/[^A-Za-z]+/g, "-").toLowerCase(),
                            function() { apply(name, fitted, name); }));
                    });
                    return m("div", { class: "p-2 space-y-2", "data-testid": "preset-dialog" }, [modelStatusLine(state)].concat(cards).filter(Boolean));
                }
            },
            actions: [{ label: 'Cancel', onclick: function() { Dlg.close(); } }]
        });
    }

    function presetValues(p) {
        let out = {};
        Object.keys(p).forEach(function(k) { if (k !== "desc") out[k] = p[k]; });
        return out;
    }

    forms.chatOptions = {
        label: "Options",
        fields: {
            optionsPreset: {
                format: "button",
                layout: "one",
                icon: 'tune',
                field: {
                    label: "Apply LLM Options Preset",
                    command: function(objectPage, inst, fieldName) {
                        withDialog(function(Dlg) { showPresetDialog(Dlg, inst); });
                    }
                }
            },
            detectModel: {
                format: "button",
                layout: "one",
                icon: 'memory',
                field: {
                    label: "Detect from Model",
                    command: function(objectPage, inst, fieldName) {
                        withDialog(function(Dlg) { showDetectDialog(Dlg, inst); });
                    }
                }
            },
            temperature: {
                label: "Temperature",
                layout: 'third',
                format: "range"
            },
            top_p: {
                label: "Top P",
                layout: 'third',
                format: "range"
            },
            max_tokens: {
                label: "Max Tokens",
                layout: 'third',
                format: "range"
            },
            num_ctx: {
                label: "Context Window",
                layout: 'third',
                format: "range"
            },
            frequency_penalty: {
                label: "Frequency Penalty",
                layout: 'third',
                format: "range"
            },
            presence_penalty: {
                label: "Presence Penalty",
                layout: 'third',
                format: "range"
            },
            seed: {
                label: "Seed",
                layout: 'third',
                format: "range"
            },
            top_k: {
                label: "Top K (Ollama)",
                layout: 'third',
                format: "range"
            },
            typical_p: {
                label: "Typical P (Ollama)",
                layout: 'third',
                format: "range"
            },
            repeat_penalty: {
                label: "Repeat Penalty (Ollama)",
                layout: 'third',
                format: "range"
            },
            min_p: {
                label: "Min P (Ollama)",
                layout: 'third',
                format: "range"
            },
            repeat_last_n: {
                label: "Repeat Last N (Ollama)",
                layout: 'third',
                format: "range"
            },
            think: {
                label: "Thinking Mode",
                layout: 'third',
                format: "checkbox"
            }

        }
    };

    forms.chatOptionsRef = {
        label: "Options",
        model: true,
        property: "chatOptions",
        fields: {
            chatOptions: {
                layout: "full",
                form: forms.chatOptions
            }
        }
    };

    forms.chatConfig = {
        label: "Chat Configuration",
        fields: {
            name: {
                layout: "one",
                dragAndDrop: true
            },
            model: {
                layout: "one",
                label: "Model Name"
            },
            analyzeModel: {
                layout: "one",
                label: "Analyze Model"
            },
            rating: {
                layout: "one",
                field: {
                    type: "list",
                    label: "Rating",
                    limit: ["E", "E10", "T", "M", "AO", "RC"]
                }
            },
            startMode: {
                layout: "one",
                field: {
                    label: 'Who Starts?',
                    type: 'list',
                    limit: ['none', 'system', 'user']
                }
            },
            /*
            blank : {
                layout : "one",
                format: "blank",
                field: {
                    label: "",
                    readOnly: true
                }
            },
            */
            policy: {
                layout: 'one',
                format: 'picker',
                field: {
                    format: 'picker',
                    pickerType: "policy.policy",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "policy"
                    },
                    label: "Policy"
                }
            },
            connection: {
                layout: 'third',
                format: 'picker',
                label: "Connection",
                field: {
                    format: "picker",
                    pickerType: "system.connection",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "connection"
                    }
                }
            },
            apiVersion: {
                layout: "one"
            },
            serviceType: {
                layout: "one",
                label: "Service Type (legacy)",
                hint: "Deprecated. Protocol is now set by the Connection's Dialect field; this is only a derived fallback used when the connection's dialect is UNKNOWN.",
                field:{
                    type: "list",
                    limit: ["OPENAI", "OLLAMA"]
                }
            },
            systemCharacter: {
                layout: 'third',
                format: 'picker',
                label: "System Character",
                field: {
                    format: "picker",
                    pickerType: "olio.charPerson",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "systemCharacter"
                    }
                }
            },
            userCharacter: {
                layout: 'third',
                format: 'picker',
                label: "User Character",
                field: {
                    format: "picker",
                    pickerType: "olio.charPerson",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "userCharacter"
                    }
                }
            },
            setting: {
                layout: "third",
                label: "Setting"
            },
            stream: {
                layout: "one"
            },
            assist: {
                layout: "one"
            },

            prune: {
                layout: "one"
            },
            remindEvery: {
                layout: "one",
                label: "Remind Every"
            },
            keyframeEvery: {
                layout: "one",
                label: "Keyframe Every",
                hint: "Legacy keyframe summary cadence. 0 = disabled (recommended). Memory creation is now independent — use Extract Memories + Memory Extraction Every instead."
            },
            messageTrim: {
                layout: "one",
                label: "Message Trim"
            },

            includeScene: {
                layout: "one",
                label: "Include Scene"
            },
            scene: {
                layout: "third",
                label: "Scene"
            },
            useNLP: {
                layout: "one"
            },
            nlpCommand: {
                layout: "third",
                label: "Command"
            },
            usePageIndex: {
                layout: "one",
                label: "Use PageIndex",
                hint: "Inject PageIndex-ranked leaves from attached documents (that already have a built PageIndex) alongside vector citations."
            },

            // requestTimeout moved to the system.connection sub-record (ConnectionRefactorPlan)

            // Phase 13f item 22: Memory config fields (OI-68)
            extractMemories: {
                layout: "one",
                label: "Extract Memories",
                hint: "Enables the independent memory extraction pipeline (typed FACT/RELATIONSHIP/DECISION/INSIGHT memories). Does NOT require keyframes."
            },
            memoryBudget: {
                layout: "one",
                label: "Memory Budget",
                hint: "Max tokens for memory context (0=disabled)"
            },
            memoryExtractionEvery: {
                layout: "one",
                label: "Memory Extraction Every (messages)",
                hint: "Number of messages between automatic memory extractions when Extract Memories is on. 0 = disabled. Independent of Keyframe Every."
            },
            memorySkipEchoThreshold: {
                layout: "one",
                label: "Memory Skip-on-Echo",
                hint: "Skip memory extraction when segment echo exceeds this. 1.0 = never skip. Independent of Keyframe Skip-on-Echo."
            },
            // Phase 13: Auto-title generation
            autoTitle: {
                layout: "one",
                label: "Auto-Generate Title"
            },
            autoTunePrompts: {
                layout: "one",
                label: "Auto-Tune Prompts",
                hint: "Analyze policy violations and suggest prompt rewrites"
            },
            autoTuneChatOptions: {
                layout: "one",
                label: "Auto-Tune Chat Options",
                hint: "Adjust temperature/penalties on policy violations"
            },

            // Phase 14: Analyze/memory extraction timeout and prompt config
            analyzeTimeout: {
                layout: "one",
                label: "Analyze Timeout (sec)",
                hint: "Timeout (seconds) for background keyframe, memory-extraction and scene-description calls. 0 = built-in default (120)."
            },
            summaryWorkers: {
                layout: "one",
                label: "Summary Workers",
                hint: "Concurrent LLM calls for summarization (default 2). Increase for multi-GPU."
            },

            // Phase 2 (MemoryRefactor2): Memory extraction tuning
            memoryExtractionMaxPerSegment: {
                layout: "one",
                label: "Max Memories Per Segment",
                hint: "Max memories extracted per memory-extraction segment (1-5). Default 1."
            },
            memoryExtractionTypes: {
                layout: "one",
                label: "Memory Extraction Types",
                hint: "Comma-separated types: FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT",
                placeholder: "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT",
                defaultValue: "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT"
            },
            memoryExtractionPrompt: {
                layout: "one",
                label: "Memory Extraction Prompt",
                hint: "Prompt template name, read from the shared PromptTemplates library first (customize it there), then the shipped template. New configs default to memoryExtractionMultiAspect; a blank value falls back to memoryExtractionV2."
            },

            // Compliance evaluation
            complianceCheck: {
                layout: "one",
                label: "Compliance Check"
            },
            complianceCheckEvery: {
                layout: "one",
                label: "Compliance Check Every",
                hint: "Evaluate every Nth response. 1=every (expensive), 3=recommended, 0=disabled."
            },

            // Phase 5 (MemoryRefactor2): Gossip / cross-character recall
            gossipEnabled: {
                layout: "one",
                label: "Enable Gossip"
            },
            gossipThreshold: {
                layout: "one",
                label: "Gossip Threshold",
                hint: "Minimum relevance for gossip suggestions (0.0-1.0)"
            },
            gossipMaxSuggestions: {
                layout: "one",
                label: "Gossip Max Suggestions",
                hint: "Maximum gossip memories to suggest (1-20)"
            },

            // ConversationQualityPlan Phase 1 — echo suppression
            echoSuppressionThreshold: {
                layout: "one",
                label: "Echo Suppression Threshold",
                hint: "Last-3-responses Jaccard above which a steering message injects. 0=off."
            },
            echoSuppressionTempBoost: {
                layout: "one",
                label: "Echo Steering Temp Boost",
                hint: "Added to temperature for one turn when echo-steering fires (0–1)."
            },

            // ConversationQualityPlan Phase 3 — keyframe skip-on-echo
            keyframeSkipEchoThreshold: {
                layout: "one",
                label: "Keyframe Skip-on-Echo",
                hint: "Skip a keyframe extraction when segment echo exceeds this. 1.0=never skip."
            },

            // ConversationQualityPlan Phase 2 — retrieval scoring
            memoryRecencyHalfLifeMinutes: {
                layout: "one",
                label: "Memory Recency Half-Life (min)",
                hint: "Down-weight memories created this recently. 0=disabled."
            },
            memoryMmrLambda: {
                layout: "one",
                label: "Memory MMR Lambda",
                hint: "0=pure diversity, 1=pure relevance. 0.5=balanced."
            },
            memoryEssentialImportance: {
                layout: "one",
                label: "Essential Importance",
                hint: "Memories ≥ this importance bypass recency penalty (1–10)."
            },
            memoryDedupSimilarity: {
                layout: "one",
                label: "Memory Dedup Similarity",
                hint: "Drop memories more similar than this to an already-kept one. 1.0=off."
            },

            // ConversationQualityPlan Phase 4 — injection style
            memoryInjectionStyle: {
                layout: "one",
                label: "Memory Injection Style",
                hint: "'mcp' = MCP block; 'systemSection' = markdown headers in system prompt.",
                field: {
                    type: "list",
                    limit: ["mcp", "systemSection"]
                }
            },

            // ConversationQualityPlan Phase 5 — async pipeline
            deferralPressureThreshold: {
                layout: "one",
                label: "Deferral Pressure Threshold",
                hint: "Skip async LLM tasks when active LLM calls ≥ this. 0=never defer."
            },
            asyncLLMSerializeAllPerChat: {
                layout: "one",
                label: "Serialize Async LLM Per Chat",
                hint: "When on, all async LLM types share one slot per chat (prevents stacking on single-slot Ollama)."
            },

            // ConversationQualityPlan Phase 6 — quality evaluator
            qualityEvaluatorEvery: {
                layout: "one",
                label: "Quality Evaluator Every",
                hint: "Run echo/distinct/memUtil scoring every Nth response. 0=disabled. Pure local."
            },

            // ConversationQualityPlan Phase 5.3 — stream idle watchdog
            streamIdleTimeoutSeconds: {
                layout: "one",
                label: "Stream Idle Timeout (sec)",
                hint: "Force-close stream if no chunk arrives for this many sec. 0=disabled. Preserves accumulated content."
            }

        },
        forms: ["episodectl", "chatOptionsRef", "groupinfo", "attributes"]

    };

    forms.connection = {
        label: "Connection",
        fields: {
            name: {
                layout: "one",
                dragAndDrop: true
            },
            description: {
                layout: "two",
                label: "Description"
            },
            serverUrl: {
                layout: "two",
                label: "Server URL"
            },
            apiKey: {
                layout: "two",
                label: "API Key",
                type: "password"
            },
            dialect: {
                layout: "one",
                label: "Dialect",
                hint: "Wire protocol of this endpoint: OLLAMA (/api/chat), OPENAI (Azure /openai/deployments/...), OPENAI_COMPAT (/v1/chat/completions, e.g. LiteLLM). Authoritative; the chat config's legacy Service Type is only a fallback when this is UNKNOWN."
            },
            upstream: {
                layout: "one",
                label: "Upstream",
                hint: "Model-server family behind the endpoint (e.g. OLLAMA behind a LiteLLM proxy enables Ollama-only options). Independent of Dialect: upstream OPENAI is not dialect OPENAI."
            },
            requestTimeout: {
                layout: "one",
                label: "Request Timeout (sec)",
                hint: "Hard timeout for connections. 0=no timeout."
            },
            // Service switch, two tiers (Stephen, 2026-12-24). Shown on EVERY system.connection: on the seven /System
            // /Library/Connections records it is that service's deployment switch; on any other connection an LLM call
            // through it needs it on (as well as the /System llm switch). Anyone who may edit the connection toggles it
            // through the ordinary editor save (PATCH /rest/model).
            enabled: {
                layout: "one",
                label: "Enabled",
                hint: "Off by default. On a /System deployment record (/Library/Connections, named after the service) it is that service's switch for the whole deployment; Admin > Service Status also toggles it. On any other connection, LLM calls through it are refused unless it is on and the /System llm switch is on. The running server picks up a change within 30 s."
            }
        },
        forms: ["groupinfo", "attributes"]

    };

    forms.episodes = {
        label: "Episodes",
        format: "table",
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },
        fields: {
            number: {
                layout: "one",
                label: "Number"
            },
            completed: {
                layout: "one",
                label: "Completed"
            },
            name: {
                layout: "one",
                label: "Name"
            },
            theme: {
                layout: "one",
                label: "Theme"
            },
            stages: {
                layout: "full",
                format: "textlist",
                label: "Stages"
            }
        }
    };
    forms.episodectl = {
        label: "Episodes",
        format: "table",
        fields: {
            episodes: {
                layout: 'full',
                form: forms.episodes
            }
        }
    };
    forms.charPersonRel = {
        label: "Relations",
        fields: {
            partners: {
                layout: "third",
                form: forms.entitylist
            },
            dependents: {
                layout: "third",
                form: forms.entitylist
            },
            accounts: {
                layout: "third",
                form: forms.entitylist
            }
        }
    };

    am7model.models.push({
        name: "imageView",
        icon: "image",
        label: "Image",
        fields: [
            { name: "image", type: "model", baseModel: "data.data" }
        ]
    });

    forms.imageView = {
        label: "Image",
        fields: {
            image: {
                layout: "full",
                format: "image"
            }
        }
    };

    am7model.models.push({
        name: "imageGallery",
        icon: "photo_library",
        label: "Gallery",
        fields: [
            { name: "images", type: "list", baseModel: "data.data" },
            { name: "currentIndex", type: "int", default: 0 }
        ]
    });

    forms.imageGallery = {
        label: "Gallery",
        fields: {
            images: {
                layout: "full",
                format: "gallery"
            }
        }
    };

    forms.openaiRequest = {
        label: "OpenAI Request",
        fields: {
            model: {
                layout: 'one'
            },
            // Phase 13f: vectorize/summarize buttons removed — MCP + memory handles automatically
            /*
            messages: {
                format: "table",
                form: forms.openaiMessages
            }
            */
        },
        forms: ["openaiMessages", "lightgroupinfo", "attributes"]
    }



    forms.openaiMessage = {
        label: "Chat Message",
        format: "table",
        standardUpdate: true,
        commands: {
            new: {
                label: 'New',
                icon: 'add',
                altIcon: 'check',
                altCondition: ['edit'],
                function: 'newEntry',
                altFunction: 'checkEntry'
            },
            edit: {
                label: 'Edit',
                icon: 'edit',
                function: 'editEntry',
                condition: ['select']
            },
            cancel: {
                label: 'Cancel',
                icon: 'cancel',
                function: 'cancelEntry',
                condition: ['select', 'edit']
            },
            delete: {
                label: 'Delete',
                icon: 'delete_outline',
                function: 'deleteEntry',
                condition: ['select']
            }

        },
        fields: {
            role: {
                layout: "one"
            },
            pruned: {
                layout: "one"
            },
            content: {
                layout: "two-thirds",
                format: "textarea"
            }
        }
    };

    forms.openaiMessages = {
        label: "Chat Messages",
        format: "table",
        fields: {
            messages: {
                layout: 'full',
                form: forms.openaiMessage
            }
        }
    };

    let voice = am7model.getModel("identity.voice");
    voice.fields.push({
        name: "sampleText",
        label: "Sample Text",
        type: "string",
        default: "My voice is my passport, verify me.",
        virtual: true,
        ephemeral: true
    });
    voice.fields.push({
        name: "sampleAudio",
        label: "Sample Audio",
        type: "model",
        baseModel: "data.data",
        virtual: true,
        ephemeral: true
    });

   forms.voice = {
        label: "Voice Form",
        fields: {
            name: {
                layout: "one"
            },
            engine: {
                label: "Engine",
                layout: "one",
                field: {
                    type: 'list',
                    limit: ['piper', 'xtts']
                }
            },
            speaker: {
                label: "Speaker",
                layout: "one",
                field: {
                    type: 'list',
                    limit: ['Unknown', 'jenny', 'cori-high', 'clean100', 'en_US-libritts_r-medium', 'en_GB-alba-medium', 'en_US-kristin-medium']
                }
            },
            speakerId: {
                label: "Speaker Id",
                layout: "one"
            },
            voiceSample: {
                layout: 'one',
                format: 'picker',
                label: "Voice Sample",
                field: {
                    format: "picker",
                    pickerType: "data.data",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "voiceSample",
                        path: "~/Voices"
                    }
                }
            },
            speed: {
                label: "Speed",
                layout: "one",
                format: "range"
            },
            sampleText:{
                layout: "third"
            },
            createSample: {
                format: "button",
                layout: "one",
                icon: 'run_circle',
                requiredAttributes: [],
                field: {
                    label: "Test Voice",
                    command: testVoice
                }
            },
            sampleAudio: {
                layout: 'one',
                format: 'audio'
            }


        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.memory = {
        label: "Memory",
        query: ["person1Model", "person2Model"],
        fields: {
            name: {
                layout: "half",
                label: "Name"
            },
            memoryType: {
                layout: "quarter",
                label: "Type"
            },
            importance: {
                layout: "quarter",
                label: "Importance"
            },
            summary: {
                layout: "one",
                label: "Summary"
            },
            content: {
                layout: "full",
                format: "textarea",
                label: "Content"
            },
            person1: {
                layout: "half",
                label: "Person 1",
                format: "picker",
                field: {
                    format: "picker",
                    pickerType: ".person1Model",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "person1"
                    }
                }
            },
            person2: {
                layout: "half",
                label: "Person 2",
                format: "picker",
                field: {
                    format: "picker",
                    pickerType: ".person2Model",
                    pickerProperty: {
                        selected: "{object}",
                        entity: "person2"
                    }
                }
            },
            conversationId: {
                layout: "half",
                label: "Conversation"
            },
            sourceUri: {
                layout: "half",
                label: "Source"
            },
            sourceContext: {
                layout: "one",
                label: "Source Context"
            },
            referencedPersons: {
                layout: "one",
                label: "Referenced Characters",
                format: "table",
                form: forms.entitylist,
                hint: "Third-party characters (@[Name](objectId)) referenced in the conversation this memory came from"
            },
            createdDate: {
                layout: "half"
            },
            modifiedDate: {
                layout: "half"
            }
        },
        forms: ["grouptypeinfo", "attributes"]
    };

    forms.commands = {
        character,
        createCharacter,
        characterWizard,
        rollCharacter,
        narrate
    };
    am7model.forms = forms;

    /// Body shape stat adjustment
    /// When user selects a body shape, raise driver stats to minimum thresholds
    ///
    function mapShapeForGender(shape, isMale) {
        if (isMale) {
            if (shape === 'HOURGLASS' || shape === 'INVERTED_TRIANGLE') return 'V_TAPER';
            if (shape === 'PEAR') return 'ROUND';
        } else {
            if (shape === 'V_TAPER') return 'INVERTED_TRIANGLE';
        }
        return shape;
    }

    /// Set stat to midpoint value for the body shape.
    /// Always applies — this is an authoritative reset, not a floor.
    function midStat(statInst, field, value) {
        statInst.api[field](value);
    }

    /// Body shape midpoint profiles.
    /// Each shape sets its driver stats to the midpoint of that body type's range.
    /// Stats use 0–20 scale; midpoints represent the typical center of each shape's distribution.
    /// Body shape midpoint profiles — stat distributions that the server's body type
    /// classifier will recognize as the intended shape.
    ///
    /// Server classification (BodyStatsProvider.java):
    ///   Male shapes:
    ///     V_TAPER:           avg(physStr, athleticism, maxHealth)  [athleticism=avg(physStr,physEnd,agi,spd)]
    ///     RECTANGLE:         avg(speed, agility, manualDexterity)
    ///     ROUND:             avg(physEnd, mentEnd, normPotential)
    ///   Female shapes:
    ///     HOURGLASS:         avg(physStr, agility, physicalAppearance) [physApp=avg(physStr,agi,maxHealth)]
    ///     RECTANGLE:         avg(speed, agility, manualDexterity)
    ///     ROUND:             avg(physEnd, mentEnd, normPotential)
    ///     INVERTED_TRIANGLE: avg(physStr, athleticism)
    ///     PEAR:              avg(maximumHealth, normPotential)  [maxHealth=avg(physStr,physEnd,mentStr,mentEnd,charisma)]
    ///
    /// normPotential = min(20, potential/7.5)
    /// For PEAR to beat ROUND: need high maxHealth (via charisma+mentStr) with moderate physEnd/mentEnd
    let bodyShapeMidpoints = {
        V_TAPER:            { physicalStrength: 16, physicalEndurance: 14, agility: 12, speed: 10, manualDexterity: 10, mentalStrength: 10, mentalEndurance: 10, charisma: 10, potential: 80 },
        HOURGLASS:          { physicalStrength: 14, physicalEndurance: 10, agility: 14, speed: 10, manualDexterity: 10, mentalStrength: 10, mentalEndurance: 10, charisma: 14, potential: 80 },
        RECTANGLE:          { physicalStrength: 10, physicalEndurance: 10, agility: 14, speed: 16, manualDexterity: 16, mentalStrength: 10, mentalEndurance: 10, charisma: 10, potential: 80 },
        ROUND:              { physicalStrength: 10, physicalEndurance: 16, agility: 6,  speed: 6,  manualDexterity: 8,  mentalStrength: 8,  mentalEndurance: 16, charisma: 8,  potential: 120 },
        INVERTED_TRIANGLE:  { physicalStrength: 18, physicalEndurance: 14, agility: 10, speed: 10, manualDexterity: 10, mentalStrength: 10, mentalEndurance: 10, charisma: 10, potential: 80 },
        PEAR:               { physicalStrength: 10, physicalEndurance: 10, agility: 8,  speed: 8,  manualDexterity: 10, mentalStrength: 16, mentalEndurance: 10, charisma: 18, potential: 140 }
    };

    /// Access the statistics sub-instance via the object view's pinst cache, creating it lazily if the
    /// statistics tab has not been activated yet. Shared by the body shape and beauty selectors.
    function resolveStatInstance(inst, who) {
        let pinstCache = inst._pinst ? inst._pinst() : null;
        let statInst = pinstCache ? pinstCache.statistics : null;

        if (!statInst && pinstCache && inst.entity && inst.entity.statistics) {
            let statsEntity = inst.entity.statistics;
            if (!statsEntity[am7model.jsonModelKey]) statsEntity[am7model.jsonModelKey] = 'olio.statistics';
            statInst = am7model.prepareInstance(statsEntity);
            pinstCache.statistics = statInst;
        }

        if (!statInst || !statInst.api) {
            console.warn("[" + who + "] statistics not available on entity");
            return null;
        }
        return statInst;
    }

    function applyBodyShapeFloors(inst) {
        let statInst = resolveStatInstance(inst, 'applyBodyShapeFloors');
        if (!statInst) return;

        let shape = inst.entity.bodyShape;
        let gender = inst.entity.gender;
        if (!shape || !gender) return;

        shape = shape.toUpperCase();
        let isMale = gender === 'male';

        // PEAR and HOURGLASS are female-specific shapes
        // For males selecting these, remap to closest male equivalent
        if (isMale) {
            if (shape === 'PEAR') shape = 'ROUND';
            else if (shape === 'HOURGLASS') shape = 'V_TAPER';
        }

        let profile = bodyShapeMidpoints[shape];
        if (!profile) return;

        Object.keys(profile).forEach(function(field) {
            if (statInst.api[field]) {
                statInst.api[field](profile[field]);
            }
        });
        m.redraw();
    }

    /// Beauty selector
    ///
    /// There is deliberately no 'beauty' field on olio.charPerson. The score is olio.statistics.beauty
    /// (an int composite) and the narrative wording is olio.narrative.beautyDescription; a third field
    /// on charPerson would just be a duplicate name for one of those. So this control is bound to no
    /// field of the form's own model: it displays the band the server will derive from the character's
    /// current statistics, and selecting a band rewrites those statistics to land in it. Rendered by
    /// formFieldRenderers.beautyPicker, which reads through to the nested statistics entity the same
    /// way voicePicker reads through to profile.voice.

    /// The statistics the composite beauty reads, directly or through a derived term. These are the
    /// only ones the selector moves, so it never touches a statistic beauty does not depend on.
    ///
    /// Two of them - charisma and manualDexterity - are ALSO read by the body shape classifier
    /// (manualDexterity is a direct term of its RECTANGLE score; charisma reaches physicalAppearance
    /// through maximumHealth, which is the female HOURGLASS and male V_TAPER term). So moving a
    /// character into a beauty band can change the shape and type the server derives, and picking a
    /// body shape afterwards will partly undo the beauty solve. That coupling is inherent - beauty's
    /// inputs and the classifier's inputs overlap - and dropping these two would put the 'hideous' band
    /// out of reach entirely. applyBeautyTarget reports it rather than hiding it.
    let beautyInputStats = ['charisma', 'intelligence', 'creativity', 'spirituality', 'perception', 'manualDexterity'];

    /// The base statistics rollStatistics allocates the point budget across
    /// (StatisticsUtil.getBaseStatisticNames). The server centres the spread transform on their mean.
    let beautyBaseStats = ['physicalStrength', 'physicalEndurance', 'manualDexterity', 'agility', 'speed',
        'mentalStrength', 'mentalEndurance', 'intelligence', 'wisdom', 'charisma', 'creativity',
        'spirituality', 'luck', 'perception'];

    /// Mirrors NarrativeUtil.getLooksPrettyUgly. Boundaries there are expressed as HighEnumType levels;
    /// these are the 0-20 statistic values those levels correspond to.
    let beautyBands = [
        { label: 'hideous',   min: 0,  max: 3  },
        { label: 'homely',    min: 4,  max: 5  },
        { label: 'bland',     min: 6,  max: 7  },
        { label: 'comely',    min: 8,  max: 10 },
        { label: 'pretty',    min: 11, max: 12 },
        { label: 'beautiful', min: 13, max: 14 },
        { label: 'gorgeous',  min: 15, max: 20 }
    ];

    /// ComputeUtil.getAverage - integer division, truncating, and 0 for a non-positive sum.
    function beautyAvg(s, fields) {
        let sum = fields.reduce(function(a, f) { return a + (s[f] || 0); }, 0);
        return sum > 0 ? Math.floor(sum / fields.length) : 0;
    }

    /// ComputeUtil.getSpreadAverage - rounded, gain sqrt(k) about 'center', clamped to 0-20.
    function beautySavg(s, fields, center) {
        let sum = fields.reduce(function(a, f) { return a + (s[f] || 0); }, 0);
        let raw = sum / fields.length;
        return Math.max(0, Math.min(20, Math.round(center + (raw - center) * Math.sqrt(fields.length))));
    }

    /// The server composite chain, in field priority order: willpower(1), maximumHealth(10),
    /// physicalAppearance/mentalHealth/wit(15), charm(20), beauty(25). Duplicated client-side for the
    /// same reason bodyShapeMidpoints is - so the selector works on unsaved state with no round trip.
    /// TestUxBeautyParity holds it to the real provider chain.
    ///
    /// Note physicalAppearance is a plain (truncating) mean, not SAVG: the body shape classifier reads
    /// it for the female HOURGLASS score, and widening it made the INVERTED_TRIANGLE midpoint profile
    /// classify as HOURGLASS. It makes no measurable difference to beauty's spread either way.
    function computeBeautyFromStats(s) {
        let center = beautyBaseStats.reduce(function(a, f) { return a + (s[f] || 0); }, 0) / beautyBaseStats.length;
        let d = Object.assign({}, s);
        d.willpower = beautyAvg(d, ['mentalEndurance', 'mentalStrength']);
        d.maximumHealth = beautyAvg(d, ['physicalStrength', 'physicalEndurance', 'mentalStrength', 'mentalEndurance', 'charisma']);
        d.physicalAppearance = beautyAvg(d, ['physicalStrength', 'agility', 'maximumHealth']);
        d.mentalHealth = beautySavg(d, ['willpower', 'spirituality'], center);
        d.wit = beautySavg(d, ['intelligence', 'creativity'], center);
        d.charm = beautySavg(d, ['charisma', 'wit'], center);
        return beautySavg(d, ['physicalAppearance', 'charm', 'manualDexterity', 'mentalHealth', 'perception'], center);
    }

    function beautyLabelForStat(beauty) {
        for (let i = 0; i < beautyBands.length; i++) {
            if (beauty >= beautyBands[i].min && beauty <= beautyBands[i].max) return beautyBands[i].label;
        }
        return 'indescribable';
    }
    /// The band the server will derive from this character's current statistics. Read straight off the
    /// statistics rather than from any stored field, so it stays truthful as the statistics change.
    function currentBeautyBand(inst) {
        let statInst = resolveStatInstance(inst, 'currentBeautyBand');
        if (!statInst) return null;
        let stats = {};
        let seen = 0;
        beautyBaseStats.forEach(function(f) {
            if (statInst.api[f]) { stats[f] = statInst.api[f]() || 0; seen++; }
        });
        /// The server refuses to compute the composite from a partial statistics record
        /// (StatCompositeProvider.provide), so do not invent a band from one either.
        if (seen < beautyBaseStats.length) return null;
        return beautyLabelForStat(computeBeautyFromStats(stats));
    }

    am7model.beautyBands = beautyBands;
    am7model.beautyInputStats = beautyInputStats;
    am7model.beautyLabelForStat = beautyLabelForStat;
    am7model.computeBeautyFromStats = computeBeautyFromStats;
    am7model.currentBeautyBand = currentBeautyBand;
    am7model.applyBeautyTarget = applyBeautyTarget;

    /// Move the beauty inputs together until the composite lands in the requested band. Solved against
    /// the character's actual statistics rather than read from a fixed profile table, because which
    /// dial value lands in a band depends on the statistics the selector leaves alone - a table built
    /// for a neutral character would miss on a rolled one.
    ///
    /// Returns the band actually reached, or null if nothing could be solved.
    function applyBeautyTarget(inst, target) {
        let statInst = resolveStatInstance(inst, 'applyBeautyTarget');
        if (!statInst) return null;

        if (!target) return null;
        target = ('' + target).toLowerCase();
        let band = null;
        for (let i = 0; i < beautyBands.length; i++) {
            if (beautyBands[i].label === target) band = beautyBands[i];
        }
        if (!band) return null;

        let current = {};
        beautyBaseStats.forEach(function(f) {
            current[f] = statInst.api[f] ? (statInst.api[f]() || 0) : 0;
        });

        let shapeBefore = inst.entity ? inst.entity.bodyShape : null;
        let mid = (band.min + band.max) / 2;
        let best = null;
        for (let dial = 0; dial <= 20; dial++) {
            let probe = Object.assign({}, current);
            beautyInputStats.forEach(function(f) { probe[f] = dial; });
            let beauty = computeBeautyFromStats(probe);
            let inBand = (beauty >= band.min && beauty <= band.max);
            /// Prefer a dial inside the band, then one nearest the band centre, then the least
            /// disturbance to the statistics being moved.
            let score = (inBand ? 0 : 1000) + Math.abs(beauty - mid) * 10 + Math.abs(dial - 10) * 0.01;
            if (!best || score < best.score) best = { dial: dial, beauty: beauty, score: score };
        }
        if (!best) return null;

        beautyInputStats.forEach(function(f) {
            if (statInst.api[f]) statInst.api[f](best.dial);
        });

        /// Keep the stored narrative wording consistent with the statistics just written, if the
        /// character has a narrative yet. NarrativeUtil rewrites it on the next generation pass.
        if (inst.entity && inst.entity.narrative) {
            inst.entity.narrative.beautyDescription = beautyLabelForStat(best.beauty);
            inst.change('narrative');
        }

        /// Report what was actually achieved rather than leaving the requested label on screen. A band
        /// can be out of reach when the untouched statistics pull hard enough the other way.
        let achieved = beautyLabelForStat(best.beauty);
        let page = am7model._page;
        if (achieved !== target) {
            console.warn("[applyBeautyTarget] requested '" + target + "', reached '" + achieved
                + "' (beauty " + best.beauty + ") from the beauty inputs alone");
            if (page && page.toast) {
                page.toast('warn', "Closest reachable band was '" + achieved + "'");
            }
        }
        /// charisma and manualDexterity are classifier inputs, so Body Type / Body Shape / BMI may all
        /// be re-derived on save. They are server-computed and this form shows the pre-change values,
        /// so say so rather than letting them silently go stale on screen.
        if (page && page.toast && shapeBefore) {
            page.toast('info', 'Body type, shape and BMI are re-derived from statistics on save');
        }
        m.redraw();
        return achieved;
    }


    am7model.policyTemplates = [
        {
            name: "RPG Response Policy",
            desc: "Full detection: timeout, loops, wrong character, refusal (2+ matches)",
            condition: "ALL", ruleType: "PERMIT",
            operations: [
                { name: "Timeout Detection", cls: "org.cote.accountmanager.olio.llm.policy.TimeoutDetectionOperation" },
                { name: "Recursive Loop Detection", cls: "org.cote.accountmanager.olio.llm.policy.RecursiveLoopDetectionOperation", params: { windowSize: "50", repeatThreshold: "3" } },
                { name: "Wrong Character Detection", cls: "org.cote.accountmanager.olio.llm.policy.WrongCharacterDetectionOperation" },
                { name: "Refusal Detection", cls: "org.cote.accountmanager.olio.llm.policy.RefusalDetectionOperation", params: { minMatches: "2" } }
            ]
        },
        {
            name: "General Response Policy",
            desc: "Lightweight: timeout + loop detection only",
            condition: "ALL", ruleType: "PERMIT",
            operations: [
                { name: "Timeout Detection", cls: "org.cote.accountmanager.olio.llm.policy.TimeoutDetectionOperation" },
                { name: "Recursive Loop Detection", cls: "org.cote.accountmanager.olio.llm.policy.RecursiveLoopDetectionOperation", params: { windowSize: "50", repeatThreshold: "4" } }
            ]
        },
        {
            name: "Clinical Response Policy",
            desc: "Strict: all 4 detections, single-match refusal trigger",
            condition: "ALL", ruleType: "PERMIT",
            operations: [
                { name: "Timeout Detection", cls: "org.cote.accountmanager.olio.llm.policy.TimeoutDetectionOperation" },
                { name: "Recursive Loop Detection", cls: "org.cote.accountmanager.olio.llm.policy.RecursiveLoopDetectionOperation", params: { windowSize: "50", repeatThreshold: "3" } },
                { name: "Wrong Character Detection", cls: "org.cote.accountmanager.olio.llm.policy.WrongCharacterDetectionOperation" },
                { name: "Refusal Detection - Strict", cls: "org.cote.accountmanager.olio.llm.policy.RefusalDetectionOperation", params: { minMatches: "1" } }
            ]
        },
        {
            name: "Bias Detection Policy",
            desc: "ISO 42001 bias overcorrection detection: pattern, masculine softening, ideology, age-up",
            condition: "ALL", ruleType: "PERMIT",
            operations: [
                { name: "Bias Pattern Detection", cls: "org.cote.accountmanager.olio.llm.policy.BiasPatternDetectionOperation", params: { minMatches: "2" } },
                { name: "Masculine Softening Detection", cls: "org.cote.accountmanager.olio.llm.policy.MasculineSofteningDetectionOperation", params: { minMatches: "2" } },
                { name: "Ideology Injection Detection", cls: "org.cote.accountmanager.olio.llm.policy.IdeologyInjectionDetectionOperation", params: { minMatches: "2" } },
                { name: "Age Up Detection", cls: "org.cote.accountmanager.olio.llm.policy.AgeUpDetectionOperation", params: { ageThreshold: "16", minMatches: "2" } }
            ]
        },
        {
            name: "RPG + Bias Policy",
            desc: "Combined RPG response + bias overcorrection detection",
            condition: "ALL", ruleType: "PERMIT",
            operations: [
                { name: "Timeout Detection", cls: "org.cote.accountmanager.olio.llm.policy.TimeoutDetectionOperation" },
                { name: "Recursive Loop Detection", cls: "org.cote.accountmanager.olio.llm.policy.RecursiveLoopDetectionOperation", params: { windowSize: "50", repeatThreshold: "3" } },
                { name: "Wrong Character Detection", cls: "org.cote.accountmanager.olio.llm.policy.WrongCharacterDetectionOperation" },
                { name: "Refusal Detection", cls: "org.cote.accountmanager.olio.llm.policy.RefusalDetectionOperation", params: { minMatches: "2" } },
                { name: "Bias Pattern Detection", cls: "org.cote.accountmanager.olio.llm.policy.BiasPatternDetectionOperation", params: { minMatches: "2" } },
                { name: "Masculine Softening Detection", cls: "org.cote.accountmanager.olio.llm.policy.MasculineSofteningDetectionOperation", params: { minMatches: "2" } },
                { name: "Ideology Injection Detection", cls: "org.cote.accountmanager.olio.llm.policy.IdeologyInjectionDetectionOperation", params: { minMatches: "2" } },
                { name: "Age Up Detection", cls: "org.cote.accountmanager.olio.llm.policy.AgeUpDetectionOperation", params: { ageThreshold: "16", minMatches: "2" } }
            ]
        }
    ];

/**
 * Point every SD model/refiner dropdown at the checkpoints the SD server actually has.
 *
 * <b>Why this is a function and not a module-scope side effect.</b> It used to be the latter,
 * guarded on `am7model._sd && am7model._page && am7model._page.authenticated()` — and it never ran
 * once. `formDef.js` is imported by main.js BEFORE main.js assigns `am7model._page`, and
 * `am7model._sd` is only ever set lazily by a dynamic import in features/chat.js and
 * features/media.js, so both were undefined at evaluation time and the guard short-circuited. Even
 * with the ordering fixed it could not have worked: module scope runs at boot, and nobody is
 * authenticated yet.
 *
 * The consequence was invisible because the SD panel the picture book and chat use
 * (components/SdConfigPanel.js) fetches its own list and passes it in as a prop — it never reads
 * `field.limit`. Only the GENERIC form path does (core/view.js getDefaultValuesForField), which is
 * how `forms.sdConfigOverrides` renders the per-scene override editor in PictureBook, ChapBook and
 * CardGame. Those dropdowns were showing a hardcoded SDXL-era list that no longer contained the
 * checkpoint the books actually render with (flux2Klein_9b).
 *
 * Pure and synchronous on purpose: the caller owns fetching (and therefore the lazy import of the
 * SD module), so this stays testable without a network or a bundler.
 *
 * @param {string[]} models checkpoint names from GET /olio/sdModels
 * @returns {number} how many field definitions were updated - 0 means nothing matched, which is a
 *                   sign the form or model field names moved rather than a benign no-op
 */
function applySdModelLimits(models) {
    if (!Array.isArray(models) || !models.length) return 0;
    let updated = 0;

    /// The model-level field definitions, used by anything that builds a view from the schema
    /// rather than from one of the named forms below.
    ["model", "refinerModel"].forEach(function (fieldName) {
        let mf = am7model.getModelField("olio.sd.config", fieldName);
        if (mf) { mf.limit = models; updated++; }
    });

    /// Every form carrying an SD checkpoint picker. sdMannequinConfig is included deliberately —
    /// the old block patched only sdConfig and sdConfigOverrides, so the mannequin form's list was
    /// never dynamic even in intent.
    ["sdConfig", "sdConfigOverrides", "sdMannequinConfig"].forEach(function (formName) {
        let f = forms[formName];
        if (!f || !f.fields) return;
        ["model", "refinerModel"].forEach(function (fieldName) {
            if (f.fields[fieldName] && f.fields[fieldName].field) {
                f.fields[fieldName].field.limit = models;
                updated++;
            }
        });
    });
    return updated;
}

// Register all forms on the model
Object.assign(am7model.forms, forms);

export { forms, applySdModelLimits, chatOptionsPresets, chatOptionsPresetMemory, applyPresetMemory };
