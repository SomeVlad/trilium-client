/* Native shell integration. CKEditor 5 49.0.0 is bundled under GPL-2.0-or-later. */
'use strict';
(() => {
    const initial = JSON.parse(PocketNative.initialDocument());
    const title = document.getElementById('title');
    const fallback = document.getElementById('fallback');
    const preview = document.getElementById('preview');
    const editorHost = document.getElementById('editor-host');
    title.value = initial.title;
    const isMarkdown = initial.markdown != null;
    let editor = null, ready = false, options = window.pocketOptions || initial.options || {}, lastHtml = initial.html;
    // Language belongs to the editor UI. Note text and serialized source are never translated.
    // Keep Russian for callers that predate the native language option.
    const language = options.language === 'en' ? 'en' : 'ru';
    const text = language === 'en' ? {
        title:'Title', untitled:'Untitled', noteTitle:'Note title', source:'Source text', body:'Note text…',
        error:'Could not open the visual editor. The source text is available below.',
        libraryError:'Editor library could not be loaded', embedded:'Embedded material', embeddedHtml:'Embedded HTML',
        paragraph:'Text', heading:'Heading', plainText:'Plain text',
        includedNote:'Embedded note', includedExcerpt:'Note excerpt', attachment:'Attachment',
    } : {
        title:'Название', untitled:'Без названия', noteTitle:'Название заметки', source:'Исходный текст', body:'Текст заметки…',
        error:'Не удалось открыть визуальный редактор. Исходный текст доступен ниже.',
        libraryError:'Не удалось загрузить редактор', embedded:'Встроенный материал', embeddedHtml:'Встроенный HTML',
        paragraph:'Текст', heading:'Заголовок', plainText:'Текст',
        includedNote:'Вложенная заметка', includedExcerpt:'Фрагмент заметки', attachment:'Вложение',
    };
    document.documentElement.lang = language;
    document.documentElement.style.setProperty('--embedded-material', JSON.stringify(text.embedded));
    for (const name of ['includedNote','includedExcerpt','attachment'])
        document.documentElement.style.setProperty('--' + name, JSON.stringify(text[name]));
    title.setAttribute('aria-label', text.noteTitle);
    fallback.setAttribute('aria-label', text.source);
    document.getElementById('error').textContent = text.error;
    let dirty = false, applyingSource = false, htmlRevision = 0, titleRevision = 0;
    let editorPromise = null, editorLibraryPromise = null, fallbackActive = false;
    let titleFocusPending = !!initial.focusTitle, editingFocusApplied = false;
    const preserved = new Map(), attributes = new Map();
    let marker = 0;
    const token = () => 'pocket-' + (++marker) + '-' + Math.random().toString(36).slice(2);
    const resourceUrl = value => /^data:|^\/_note_resource\?/i.test(value) ? value : '/_note_resource?url=' + encodeURIComponent(value);
    const parsed = html => {
        const doc = document.implementation.createHTMLDocument('');
        const template = doc.createElement('template'); template.innerHTML = html;
        doc.body.append(template.content); return doc;
    };

    function preserveHtmlLineBreaks(doc) {
        // Some HTML notes contain literal line separators within a paragraph.
        // Make those separators explicit before CKEditor's whitespace normalization.
        // Structural HTML indentation and preformatted content keep their own rules.
        const blocks = 'address,article,aside,blockquote,caption,center,dd,details,dialog,dir,div,dl,dt,fieldset,figcaption,figure,' +
            'footer,form,h1,h2,h3,h4,h5,h6,header,hgroup,hr,legend,li,main,menu,nav,ol,p,pre,section,summary,table,tbody,td,tfoot,th,thead,tr,ul';
        const candidates = [doc.body, ...doc.body.querySelectorAll('p,h1,h2,h3,h4,h5,h6,div,li,td,th,blockquote')];
        for (const block of candidates) {
            if (block.querySelector(blocks)) continue;
            const tokens = [], replacements = new Map();
            const walker = doc.createTreeWalker(block, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
            let node;
            while ((node = walker.nextNode())) {
                if (node.nodeType === Node.ELEMENT_NODE) {
                    if (node.localName === 'br') tokens.push({kind:'br'});
                    continue;
                }
                let controlledWhitespace = false;
                for (let parent = node.parentElement; parent; parent = parent.parentElement) {
                    if (parent.matches('pre,textarea') || parent.style.whiteSpace) { controlledWhitespace = true; break; }
                }
                if (controlledWhitespace || !node.data.includes('\n') ||
                    (!node.data.trim() && /[\t ]/.test(node.data))) {
                    if (node.data.trim()) tokens.push({kind:'text'});
                    continue;
                }
                const parts = node.data.split('\n');
                replacements.set(node, parts.map(() => false));
                parts.forEach((part, index) => {
                    if (part.trim()) tokens.push({kind:'text'});
                    if (index < parts.length - 1) tokens.push({kind:'lf', node, index});
                });
            }
            const first = tokens.findIndex(item => item.kind !== 'lf');
            let last = tokens.length - 1;
            while (last >= 0 && tokens[last].kind === 'lf') last--;
            tokens.forEach((item, index) => {
                if (item.kind === 'lf' && index > first && index < last &&
                    tokens[index - 1]?.kind !== 'br' && tokens[index + 1]?.kind !== 'br') {
                    replacements.get(item.node)[item.index] = true;
                }
            });
            replacements.forEach((breaks, text) => {
                if (!breaks.some(Boolean)) return;
                const fragment = doc.createDocumentFragment();
                text.data.split('\n').forEach((part, index) => {
                    if (index) fragment.append(breaks[index - 1] ? doc.createElement('br') : doc.createTextNode('\n'));
                    fragment.append(doc.createTextNode(part));
                });
                text.replaceWith(fragment);
            });
        }
    }

    // Preserve executable/embedded objects as inert tokens. They are restored only in serialized data.
    function forEditing(html, rewriteResources = true, readOnlyPreview = false) {
        const doc = parsed(html);
        [...doc.body.querySelectorAll('*')].filter(node =>
            /^(script|style|iframe|object|embed|link|meta|base|template|noscript|canvas|svg|math)$/i.test(node.tagName) ||
            node instanceof HTMLUnknownElement || node.localName.includes('-')).forEach(node => {
            if (!doc.body.contains(node)) return;
            const id = token(); preserved.set(id, node.outerHTML);
            const replacement = doc.createElement('span');
            replacement.setAttribute('data-pocket-preserved', id);
            const url = node.getAttribute('src') || node.getAttribute('data-url') || '';
            if (/^(?:https?:)?\/\//i.test(url)) {
                replacement.setAttribute('data-pocket-embed-url', url);
                replacement.setAttribute('contenteditable', 'false');
                const strong = doc.createElement('strong');
                strong.textContent = node.getAttribute('title') || text.embedded;
                const address = doc.createElement('span');
                address.textContent = url;
                replacement.append(strong, doc.createElement('br'), address);
            } else replacement.textContent = text.embeddedHtml + ' · ' + node.tagName.toLowerCase();
            node.replaceWith(replacement);
        });
        if (!isMarkdown) preserveHtmlLineBreaks(doc);
        doc.body.querySelectorAll('*').forEach(node => {
            // Disable reader controls in the detached document, before autofocus or editable nodes go live.
            if (readOnlyPreview) {
                if (node.matches('input,textarea,select,button')) node.disabled = true;
                if (node.hasAttribute('contenteditable')) node.setAttribute('contenteditable', 'false');
                node.removeAttribute('autofocus');
            }
            const removed = {};
            [...node.attributes].forEach(attr => {
                if (/^on/i.test(attr.name) || attr.name === 'srcdoc' ||
                    (/^(href|src|action|formaction|xlink:href)$/i.test(attr.name) && /^\s*(javascript|vbscript):/i.test(attr.value))) {
                    removed[attr.name] = attr.value; node.removeAttribute(attr.name);
                }
            });
            // Route binary resources through native authenticated transport, preserving original URLs.
            for (const name of ['src','poster']) {
                if (rewriteResources && node.hasAttribute(name) && !/^data:|^\/_note_resource\?/i.test(node.getAttribute(name))) {
                    removed[name] = node.getAttribute(name);
                    node.setAttribute(name, resourceUrl(removed[name]));
                }
            }
            if (node.hasAttribute('srcset')) {
                removed.srcset = node.getAttribute('srcset'); node.removeAttribute('srcset');
            }
            if (Object.keys(removed).length) {
                const id = token(); attributes.set(id, removed); node.setAttribute('data-pocket-attributes', id);
            }
        });
        return doc.body.innerHTML;
    }
    function forSaving(html) {
        const doc = parsed(html);
        doc.body.querySelectorAll('[data-pocket-attributes]').forEach(node => {
            const saved = attributes.get(node.getAttribute('data-pocket-attributes'));
            node.removeAttribute('data-pocket-attributes');
            if (saved) {
                const currentSrc = node.getAttribute('src');
                const sourceChanged = saved.src != null && currentSrc != null && currentSrc !== saved.src && currentSrc !== resourceUrl(saved.src);
                Object.entries(saved).forEach(([name, value]) => {
                    if ((name === 'src' || name === 'poster') && node.hasAttribute(name) &&
                        node.getAttribute(name) !== value && node.getAttribute(name) !== resourceUrl(value)) return;
                    if (name === 'srcset' && sourceChanged) return;
                    node.setAttribute(name, value);
                });
            }
        });
        doc.body.querySelectorAll('[data-pocket-preserved]').forEach(node => {
            const saved = preserved.get(node.getAttribute('data-pocket-preserved'));
            if (saved != null) {
                const template = doc.createElement('template'); template.innerHTML = saved;
                node.replaceWith(template.content);
            }
        });
        return doc.body.innerHTML;
    }
    function forSavingMarkdown(value) {
        // Only restore our marked HTML fragments; surrounding Markdown, code fences and spacing stay source text.
        const marked = /<([a-z][a-z0-9:-]*)\b[^>]*data-pocket-(?:preserved|attributes)=[^>]*>/gi;
        let result = '', position = 0, match;
        while ((match = marked.exec(value))) {
            const tag = match[1], start = match.index;
            let end = marked.lastIndex;
            if (!/^(?:img|br|hr|input|source|meta|link)$/i.test(tag)) {
                const tags = new RegExp('<(\\/?)' + tag + '\\b[^>]*>', 'gi');
                tags.lastIndex = end;
                let depth = 1, nested;
                while (depth && (nested = tags.exec(value))) { depth += nested[1] ? -1 : 1; end = tags.lastIndex; }
                if (depth) continue;
            }
            result += value.slice(position, start) + forSaving(value.slice(start, end));
            position = end; marked.lastIndex = end;
        }
        return result + value.slice(position);
    }
    function sourceArea() { return document.querySelector('.ck-source-editing-area textarea'); }
    // Each mounted document owns its timer. Bound the wait even during continuous
    // typing, and snapshot synchronously before every handoff to Android.
    let pendingFlush = null, deliveredRevision = 0;
    function scheduleFlush() {
        if (applyingSource) return;
        dirty = true;
        if (pendingFlush === null) pendingFlush = setTimeout(flush, 180);
    }
    function collectChanges() {
        if (!ready || applyingSource) return false;
        if (!editor && fallbackActive) {
            if (lastHtml !== fallback.value) { lastHtml = fallback.value; htmlRevision++; }
        } else if (dirty) {
            const source = sourceArea();
            const data = source ? source.value : editor.getData();
            const html = isMarkdown ? forSavingMarkdown(data) : forSaving(data);
            if (html !== lastHtml) { lastHtml = html; htmlRevision++; }
            dirty = false;
        }
        return true;
    }
    function snapshot() {
        if (!collectChanges()) return null;
        return JSON.stringify({html:lastHtml,title:title.value,htmlRevision,titleRevision});
    }
    function flush() {
        clearTimeout(pendingFlush);
        pendingFlush = null;
        if (collectChanges() && deliveredRevision !== htmlRevision) {
            PocketNative.htmlChanged(lastHtml, htmlRevision);
            deliveredRevision = htmlRevision;
        }
    }
    function resizeTitle() { title.style.height = 'auto'; title.style.height = title.scrollHeight + 'px'; }
    title.addEventListener('input', () => { resizeTitle(); titleRevision++; PocketNative.titleChanged(title.value, titleRevision); });
    function focusBody() {
        if (!ready || !options.editing || (!editor && !fallbackActive)) return;
        if (editor) editor.editing.view.focus();
        else fallback.focus();
    }
    function enterBody(event) {
        if (!options.editing || event.isComposing) return;
        event.preventDefault();
        titleFocusPending = false;
        focusBody();
    }
    title.addEventListener('keydown', event => { if (event.key === 'Enter') enterBody(event); });
    // Some Android keyboards send only beforeinput for their Next/Enter action.
    title.addEventListener('beforeinput', event => {
        if (event.inputType === 'insertParagraph' || event.inputType === 'insertLineBreak') enterBody(event);
    });
    function focusForEditing() {
        if (!ready || !options.editing || (!editor && !fallbackActive) || editingFocusApplied) return false;
        editingFocusApplied = true;
        if (titleFocusPending) {
            titleFocusPending = false;
            title.focus(); title.setSelectionRange(title.value.length, title.value.length);
        } else focusBody();
        return true;
    }
    document.addEventListener('input', event => {
        if (event.target.matches('.ck-source-editing-area textarea')) { dirty = true; flush(); }
    }, true);
    document.addEventListener('focusin', event => {
        document.body.classList.toggle('body-focus', event.target !== title);
    });
    document.addEventListener('click', event => {
        const include = event.target.closest('figure.include-note, section.include-note');
        if (include && !event.target.closest('a[href], [data-url], oembed[url], [data-pocket-embed-url]') &&
            (!options.editing || preview.contains(include))) {
            event.preventDefault(); event.stopPropagation();
            const attachmentId = include.getAttribute('data-attachment-id');
            const noteId = include.getAttribute('data-note-id');
            if (/^[A-Za-z0-9_]{4,32}$/.test(attachmentId || ''))
                PocketNative.openLink('api/attachments/' + attachmentId + '/download');
            else if (/^[A-Za-z0-9_]{4,32}$/.test(noteId || '')) PocketNative.openNote('#root/' + noteId);
            return;
        }
        const link = event.target.closest('a[href], [data-url], oembed[url], [data-pocket-embed-url]');
        if (link && (!options.editing || preview.contains(link))) {
            event.preventDefault(); event.stopPropagation();
            const url = link.getAttribute('href') || link.getAttribute('data-url') || link.getAttribute('url') || link.getAttribute('data-pocket-embed-url');
            if (/^#root\/[A-Za-z0-9_\/-]+(?:\?[^#]*)?$/.test(url)) {
                const params = new URLSearchParams(url.split('?')[1] || '');
                const attachmentId = params.get('attachmentId');
                if (/^[A-Za-z0-9_]{4,32}$/.test(attachmentId || '') && params.getAll('attachmentId').length === 1)
                    PocketNative.openLink('api/attachments/' + attachmentId + '/download');
                else PocketNative.openNote(url);
            }
            else if (url.startsWith('#')) {
                try { document.getElementById(decodeURIComponent(url.slice(1)))?.scrollIntoView({behavior:'smooth'}); } catch (_) { }
            } else PocketNative.openLink(url);
        }
    }, true);
    document.addEventListener('keydown', event => {
        if (!options.editing && (event.key === 'Enter' || event.key === ' ') &&
            event.target.matches('figure.include-note, section.include-note')) {
            event.preventDefault(); event.target.click();
        }
    });
    function configure(next) {
        const wasEditing = !!options.editing;
        if (wasEditing && !next.editing) flush();
        options = next || {};
        for (const key of ['background','foreground','muted','surface','border','accent']) {
            if (options[key]) document.documentElement.style.setProperty('--' + key, options[key]);
        }
        document.body.classList.toggle('editing', !!options.editing);
        document.body.classList.toggle('keyboard-visible', !!options.keyboardVisible);
        title.readOnly = !options.editing || (!editor && !fallbackActive);
        title.placeholder = options.editing ? text.title : text.untitled;
        fallback.readOnly = !options.editing;
        if (!options.editing) editingFocusApplied = false;
        if (editor) {
            if (options.editing) editor.disableReadOnlyMode('native');
            else {
                const plugin = editor.plugins.get('SourceEditing');
                if (plugin.isSourceEditingMode) plugin.isSourceEditingMode = false;
                editor.enableReadOnlyMode('native');
            }
        }
        if (options.editing && !editor && !editorPromise && !fallbackActive) initializeEditor();
        resizeTitle();
    }
    let savedSelection = null;
    function saveSelection() {
        if (!options.editing || !ready) return false;
        const area = sourceArea() || (fallbackActive ? fallback : null);
        savedSelection = area ? {start:area.selectionStart, end:area.selectionEnd} :
            editor ? {range:editor.model.document.selection.getFirstRange()?.clone()} : null;
        return savedSelection != null;
    }
    const escapeHtml = value => value.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
    const escapeMarkdown = value => value.replace(/[\\`*_{}\[\]()#+.!<>|-]/g,'\\$&').replace(/[\r\n]/g,' ');
    function insertLink(href, label) {
        if (!options.editing || !ready) return false;
        const area = sourceArea() || (fallbackActive ? fallback : null);
        if (area) {
            const start = savedSelection?.start ?? area.selectionStart, end = savedSelection?.end ?? area.selectionEnd;
            const value = isMarkdown ? '[' + escapeMarkdown(label) + '](' + href + ')' :
                '<a href="' + escapeHtml(href) + '">' + escapeHtml(label) + '</a>';
            area.setRangeText(value, start, end, 'end');
            area.dispatchEvent(new Event('input', { bubbles: true }));
            dirty = true; savedSelection = null; flush(); return true;
        }
        if (!editor) return false;
        editor.model.change(writer => {
            if (savedSelection?.range) {
                try { writer.setSelection(savedSelection.range); } catch (_) { /* current selection remains valid */ }
            }
            const attrs = Object.fromEntries(editor.model.document.selection.getAttributes());
            attrs.linkHref = href;
            editor.model.insertContent(writer.createText(label, attrs));
            writer.removeSelectionAttribute('linkHref');
        });
        savedSelection = null; dirty = true; flush(); return true;
    }
    function insertNoteLink(noteId, label) {
        if (noteId === 'root' || !/^[A-Za-z0-9_]{4,32}$/.test(noteId)) return false;
        return insertLink('#root/' + noteId, label || noteId);
    }
    function reserveAttachment(anchor, label) {
        if (!/^[a-f0-9-]{36}$/.test(anchor)) return false;
        const current = snapshot();
        if (current && JSON.parse(current).html.includes('#pocket-upload-' + anchor)) return true;
        return insertLink('#pocket-upload-' + anchor, label || '…');
    }
    function cancelAttachment(anchor) {
        if (!options.editing || !ready || !/^[a-f0-9-]{36}$/.test(anchor)) return false;
        const href = '#pocket-upload-' + anchor;
        const area = sourceArea() || (fallbackActive ? fallback : null);
        if (area) {
            const pattern = isMarkdown ? new RegExp('\\[(?:\\\\.|[^\\]\\n])*]\\(<?' + href + '>?\\)', 'g') :
                new RegExp('<a\\b(?=[^>]*\\bhref=["\\\']' + href + '["\\\'])[^>]*>[\\s\\S]*?</a>', 'gi');
            area.value = area.value.replace(pattern, '');
            area.dispatchEvent(new Event('input', { bubbles: true }));
        } else if (editor) {
            const ranges = [];
            for (const item of editor.model.createRangeIn(editor.model.document.getRoot()).getItems()) {
                if (item.is('$textProxy') && item.getAttribute('linkHref') === href)
                    ranges.push(editor.model.createRange(editor.model.createPositionAt(item.parent,item.startOffset),
                        editor.model.createPositionAt(item.parent,item.endOffset)));
            }
            editor.model.change(writer => ranges.reverse().forEach(range => writer.remove(range)));
        } else return false;
        dirty = true; flush(); return true;
    }
    window.pocket = { configure, flush, snapshot, focusForEditing, saveSelection, insertNoteLink, reserveAttachment, cancelAttachment,
        get editor() { return editor; },
        get ready() { return ready; }, get editorInitializing() { return !!editorPromise && !editor && !fallbackActive; } };
    function loadEditorLibrary() {
        if (editorLibraryPromise) return editorLibraryPromise;
        function loadScript(src) {
            return new Promise((resolve, reject) => {
                const script = document.createElement('script');
                script.src = src;
                script.onload = resolve;
                script.onerror = () => reject(new Error(text.libraryError));
                document.head.append(script);
            });
        }
        editorLibraryPromise = (async () => {
            if (!window.CKEDITOR) await loadScript('vendor/ckeditor5.umd.js');
            if (language === 'ru' && !window.CKEDITOR_TRANSLATIONS?.ru) await loadScript('vendor/ru.umd.js');
            return window.CKEDITOR;
        })();
        return editorLibraryPromise;
    }
    function createEditor(C) {
        class PocketBoundary extends C.Plugin {
            afterInit() {
                const instance = this.editor;
                // Keep block-reference ownership in the model, including after Enter,
                // undo and paste. Fixing only the serialized HTML would let a later edit
                // move the same id to the previously empty half of a split paragraph.
                let blockOwners = new Map();
                instance.model.document.registerPostFixer(writer => {
                    // Typing in a paragraph cannot duplicate or move a block ID.
                    // Keep the full ownership check for splits, paste, undo and attributes.
                    const changes = instance.model.document.differ.getChanges();
                    if (changes.every(change => (change.type === 'insert' || change.type === 'remove') &&
                        change.name === '$text')) return false;
                    const groups = new Map(), nextOwners = new Map();
                    const attribute = 'data-trilium-block-id';
                    for (const item of instance.model.createRangeIn(instance.model.document.getRoot()).getItems()) {
                        if (!item.is('element')) continue;
                        for (const [key, bundle] of item.getAttributes()) {
                            const id = key.startsWith('html') && bundle?.attributes?.[attribute];
                            if (typeof id !== 'string' || !id) continue;
                            if (!groups.has(id)) groups.set(id, []);
                            groups.get(id).push({item, key, bundle});
                        }
                    }
                    const hasContent = item => [...instance.model.createRangeIn(item).getItems()].some(child =>
                        (child.is('$textProxy') && child.data.trim()) || (child.is('element') && instance.model.schema.isObject(child)));
                    let changed = false;
                    groups.forEach((entries, id) => {
                        const previous = blockOwners.get(id);
                        let owner = entries.find(entry => entry.item === previous?.item && entry.key === previous?.key) || entries[0];
                        if (!hasContent(owner.item)) owner = entries.find(entry => hasContent(entry.item)) || owner;
                        nextOwners.set(id, owner);
                        for (const entry of entries) if (entry !== owner) {
                            const attributes = {...entry.bundle.attributes}; delete attributes[attribute];
                            writer.setAttribute(entry.key, {...entry.bundle, attributes}, entry.item);
                            changed = true;
                        }
                    });
                    blockOwners = nextOwners;
                    return changed;
                });
                const nativeToView = instance.data.processor.toView.bind(instance.data.processor);
                if (isMarkdown) {
                    const html = new C.HtmlDataProcessor(instance.data.viewDocument);
                    const nativeToData = instance.data.processor.toData.bind(instance.data.processor);
                    instance.data.processor.toData = view => {
                        const doc = parsed(html.toData(view));
                        const raw = new Map();
                        doc.body.querySelectorAll('[data-pocket-preserved],[data-pocket-attributes]').forEach(node => {
                            if (!doc.body.contains(node)) return;
                            const id = 'POCKETRAW' + token().replace(/[^a-z0-9]/gi, '');
                            raw.set(id, forSaving(node.outerHTML)); node.replaceWith(doc.createTextNode(id));
                        });
                        let output = nativeToData(html.toView(doc.body.innerHTML));
                        raw.forEach((fragment, id) => { output = output.split(id).join(fragment); });
                        return output;
                    };
                    const clipboard = instance.data.htmlProcessor;
                    const clipboardToView = clipboard.toView.bind(clipboard);
                    clipboard.toView = raw => clipboardToView(forEditing(raw, false));
                    const markdownInput = new C.MarkdownGfmMdToHtml();
                    instance.data.processor.toView = raw => html.toView(forEditing(markdownInput.parse(raw), false));
                } else instance.data.processor.toView = html => nativeToView(forEditing(html));
                instance.conversion.for('editingDowncast').add(dispatcher => {
                    function imageUnder(element) {
                        if (!element) return null;
                        if (element.is('element','img')) return element;
                        if (element.getChildren) for (const child of element.getChildren()) {
                            const found = imageUnder(child); if (found) return found;
                        }
                        return null;
                    }
                    for (const model of ['imageBlock','imageInline']) dispatcher.on('attribute:src:' + model, (event, data, api) => {
                        const image = imageUnder(api.mapper.toViewElement(data.item));
                        if (image && data.attributeNewValue != null) api.writer.setAttribute('src',resourceUrl(data.attributeNewValue),image);
                    }, {priority:'lowest'});
                });
            }
        }
        const plugins = ['Essentials','Paragraph','Bold','Italic','Underline','Strikethrough','Subscript','Superscript',
            'Heading','List','ListProperties','TodoList','Indent','IndentBlock','BlockQuote','Code','CodeBlock','Link','AutoLink',
            'Autoformat','HorizontalLine','Image','ImageCaption','ImageStyle','ImageToolbar','ImageInsertViaUrl',
            'Table','TableToolbar','TableCaption','TableProperties','TableCellProperties','GeneralHtmlSupport','SourceEditing',
            'FontColor','FontBackgroundColor','FontSize','FontFamily','Alignment','RemoveFormat','PasteFromOffice','HtmlComment']
            .map(name => C[name]).filter(Boolean);
        plugins.push(PocketBoundary);
        if (isMarkdown) plugins.push(C.Markdown);
        const codeLanguages = ['plaintext','javascript','python','bash','json','html','css','sql'];
        // v0.107 inline sources use both Mermaid and MIME-style language names.
        // Register the document's names so CodeBlock does not add language-plaintext.
        parsed(initial.html).querySelectorAll('pre code[class]').forEach(code => {
            for (const name of code.classList) if (/^language-[A-Za-z0-9_+-]+$/.test(name))
                codeLanguages.push(name.slice('language-'.length));
        });
        return C.ClassicEditor.create(document.getElementById('editor'), {
            licenseKey:'GPL', plugins, language,
            translations:language === 'ru' ? [window.CKEDITOR_TRANSLATIONS] : [],
            initialData:isMarkdown ? initial.markdown : initial.html,
            toolbar:{items:['undo','redo','|','bold','italic','heading','|','bulletedList','numberedList','todoList',
                '|','link','insertTable','insertImageViaUrl','blockQuote','codeBlock','horizontalLine',
                ...(isMarkdown ? [] : ['|','fontColor','fontBackgroundColor','alignment']), 'outdent','indent','sourceEditing'],shouldNotGroupWhenFull:false},
            image:{toolbar:['imageTextAlternative','toggleImageCaption','imageStyle:inline','imageStyle:block']},
            table:{contentToolbar:isMarkdown ? ['tableColumn','tableRow','mergeTableCells'] : ['tableColumn','tableRow','mergeTableCells','tableProperties','tableCellProperties']},
            heading:{options:[{model:'paragraph',title:text.paragraph,class:'ck-heading_paragraph'}, ...[1,2,3,4,5,6].map(n =>
                ({model:'heading'+n,view:'h'+n,title:text.heading+' '+n,class:'ck-heading_heading'+n}))]},
            // Trilium anchor links target empty <a id="…"></a> bookmarks.
            // General HTML Support otherwise removes them when nearby text changes.
            htmlSupport:{allowEmpty:['a'],allow:[{name:/.*/,attributes:true,classes:true,styles:true}]},
            link:{addTargetToExternalLinks:false,defaultProtocol:'https://'},
            list:{properties:{styles:true,startIndex:true,reversed:true}},
            root:{placeholder:text.body},
            codeBlock:{languages:[...new Set(codeLanguages)].map(language => ({language,
                label:({plaintext:text.plainText,javascript:'JavaScript',python:'Python',bash:'Shell',json:'JSON',html:'HTML',css:'CSS',sql:'SQL'})[language] || language}))},
        });
    }
    function initializeEditor() {
        if (editor || editorPromise || fallbackActive) return;
        // HTML reading never pays for parsing the editor bundle; create it only when editing is requested.
        editorPromise = loadEditorLibrary().then(createEditor).then(instance => {
            editor = instance;
            ready = true;
            editor.model.document.on('change:data', scheduleFlush);
            // Source editing may only update the model when exiting; input capture flushes its raw value immediately.
            const sourcePlugin = editor.plugins.get('SourceEditing');
            // Capture the last visual edit before the source plugin switches data providers.
            sourcePlugin.on('change:isSourceEditingMode', (_, __, enabled) => {
                if (enabled && dirty) flush();
            }, { priority: 'highest' });
            const updateSource = sourcePlugin.updateEditorData.bind(sourcePlugin);
            sourcePlugin.updateEditorData = (...args) => {
                applyingSource = true;
                try { return updateSource(...args); }
                finally { applyingSource = false; dirty = false; }
            };
            sourcePlugin.on('change:isSourceEditingMode', () => {
                queueMicrotask(() => { const area = sourceArea(); if (area && !isMarkdown) area.value = forSaving(area.value); });
            });
            configure(options);
            preview.hidden = true;
            preview.replaceChildren();
            preview.classList.remove('ck-content');
            editorHost.hidden = false;
            resizeTitle();
            editor.ui.update();
            PocketNative.editorReady();
        }).catch(showFallback);
    }
    function showFallback(error) {
        window.pocket.failure = String(error.name || 'Error') + ':' + String(error.message || '').split(/[\n{]/)[0].slice(0,100);
        // An initialization failure still offers exact source; opening it never reports an edit.
        editorHost.hidden = true;
        preview.hidden = true;
        document.getElementById('error').hidden = false;
        fallbackActive = true;
        fallback.hidden = false; fallback.value = lastHtml; ready = true;
        fallback.addEventListener('input', flush); configure(options);
        PocketNative.editorReady();
    }
    function showPreview(html) {
        // forEditing removes active content and rewrites binary URLs through the existing native boundary.
        preview.innerHTML = forEditing(html, true, true);
        // Display-only accessibility never enters the editor or saved note source.
        preview.querySelectorAll('figure.include-note, section.include-note').forEach(node => {
            node.setAttribute('role', 'link'); node.tabIndex = 0;
            node.setAttribute('aria-label', node.querySelector('figcaption')?.textContent.trim() ||
                (node.hasAttribute('data-attachment-id') ? text.attachment : node.hasAttribute('data-block') ? text.includedExcerpt : text.includedNote));
        });
        // The bundled Markdown parser removes task-list classes. Mark only the
        // preview; the original Markdown and editing pipeline remain untouched.
        if (isMarkdown) preview.querySelectorAll('li input[type="checkbox"]').forEach(input => {
            input.closest('li').classList.add('pocket-task-item');
        });
        configure(options);
        if (!options.editing) { ready = true; PocketNative.editorReady(); }
    }
    if (isMarkdown) {
        // The native parser runs on the bridge thread. Keep the original Markdown as
        // the sole edit source and apply the same inert preview policy as for HTML.
        if (options.editing) initializeEditor();
        else {
            try {
                const html = PocketNative.markdownPreview();
                if (typeof html !== 'string') throw new Error('Markdown preview unavailable');
                showPreview(html);
            }
            catch (error) {
                loadEditorLibrary().then(C => showPreview(new C.MarkdownGfmMdToHtml().parse(initial.markdown))).catch(showFallback);
            }
        }
    } else {
        try { showPreview(initial.html); } catch (error) { showFallback(error); }
    }
    document.addEventListener('visibilitychange', () => { if (document.hidden) flush(); });
    window.addEventListener('pagehide', flush);
})();
