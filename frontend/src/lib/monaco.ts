import { loader } from '@monaco-editor/react';
import * as monaco from 'monaco-editor/editor/editor.api.js';
import EditorWorker from 'monaco-editor/editor/editor.worker.js?worker';
import 'monaco-editor/features/register.all.js';
import 'monaco-editor/languages/definitions/python/register.js';

/**
 * Serves the code editor from this app. The wrapper's default downloads it from a public CDN when
 * a module is opened, which fails without internet access and would run foreign code in the
 * session. Only Python is included; modules are written in nothing else.
 */
self.MonacoEnvironment = { getWorker: () => new EditorWorker() };
loader.config({ monaco });
