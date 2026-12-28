/*
 * Grafana data source of the platform (INT-01), written without a build step.
 * Every request goes through Grafana's server, which adds the tenant's token and the name of the
 * signed-in user. The platform decides what that user may read (GrafanaDataResource).
 */
define(['react', '@grafana/data', '@grafana/runtime', '@grafana/ui'], function (React, data, runtime, ui) {
  'use strict';
  const h = React.createElement;
  const TYPES = { time: data.FieldType.time, number: data.FieldType.number, string: data.FieldType.string, boolean: data.FieldType.boolean, json: data.FieldType.other };
  const AGGREGATES = [
    { label: 'Average', value: 'avg' }, { label: 'Minimum', value: 'min' }, { label: 'Maximum', value: 'max' },
    { label: 'Sum', value: 'sum' }, { label: 'Count', value: 'count' }, { label: 'None (rows)', value: '' },
  ];
  const message = (error) => (error && error.data && (error.data.error || error.data.message)) || (error && error.statusText) || String((error && error.message) || error);

  class DataSource extends data.DataSourceApi {
    constructor(settings) {
      super(settings);
      this.url = settings.url;
    }

    async request(method, path, body) {
      try {
        const response = await new Promise((resolve, reject) => {
          runtime.getBackendSrv().fetch({ method, url: this.url + path, data: body, showErrorAlert: false }).subscribe({ next: resolve, error: reject });
        });
        return response.data;
      } catch (error) {
        throw new Error(message(error));
      }
    }

    getDefaultQuery() {
      return { aggregate: 'avg', fields: [], labels: [], filters: [] };
    }

    filterQuery(query) {
      return !query.hide && !!query.table && (!query.aggregate || (query.fields || []).length > 0);
    }

    tables() { return this.request('GET', '/tables'); }
    columns(table) { return this.request('GET', '/tables/' + encodeURIComponent(table) + '/columns'); }

    async query(options) {
      const frames = await Promise.all(options.targets.filter((q) => this.filterQuery(q)).map((q) => this.run(q, options)));
      return { data: frames.flat() };
    }

    /** One value or the values of a variable, as a list. */
    values(text, scopedVars) {
      let list = [];
      const plain = runtime.getTemplateSrv().replace(text, scopedVars, (value) => { list = Array.isArray(value) ? value : [value]; return ''; });
      return list.length > 0 && plain === '' ? list.map(String) : [runtime.getTemplateSrv().replace(text, scopedVars)];
    }

    async run(query, options) {
      const replace = (text) => runtime.getTemplateSrv().replace(text, options.scopedVars);
      const answer = await this.request('POST', '/query', {
        table: replace(query.table), fields: (query.fields || []).map(replace), labels: (query.labels || []).map(replace),
        aggregate: query.aggregate || null, intervalMs: options.intervalMs, from: options.range.from.valueOf(), to: options.range.to.valueOf(),
        filters: (query.filters || []).filter((f) => f.field && f.value).map((f) => ({ field: replace(f.field), values: this.values(f.value, options.scopedVars) })),
      });
      const notices = answer.truncated ? [{ severity: 'warning', text: 'Only the latest ' + answer.rows.length + ' rows are shown. Choose a shorter time range or a calculation.' }] : [];
      const labelled = answer.columns.map((c, i) => (c.label ? i : -1)).filter((i) => i >= 0);
      const shown = answer.columns.map((c, i) => (c.label ? -1 : i)).filter((i) => i >= 0);
      const groups = new Map();
      for (const row of answer.rows) {
        const key = JSON.stringify(labelled.map((i) => row[i]));
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(row);
      }
      if (groups.size === 0) groups.set('[]', []);
      return [...groups.values()].map((rows) => {
        const labels = rows.length ? Object.fromEntries(labelled.map((i) => [answer.columns[i].name, String(rows[0][i])])) : {};
        return data.createDataFrame({
          refId: query.refId, meta: { notices },
          fields: shown.map((i) => ({
            name: answer.columns[i].name, type: TYPES[answer.columns[i].type] || data.FieldType.string, config: {},
            labels: answer.columns[i].name === answer.time || labelled.length === 0 ? undefined : labels, values: rows.map((row) => row[i]),
          })),
        });
      });
    }

    /** Variables: "table.field" lists the different values of a field. */
    async metricFindQuery(query) {
      const text = runtime.getTemplateSrv().replace(typeof query === 'string' ? query : (query && query.query) || '');
      if (!text) return (await this.tables()).map((name) => ({ text: name }));
      const dot = text.indexOf('.');
      if (dot < 0) return (await this.columns(text)).map((c) => ({ text: c.name }));
      const values = await this.request('GET', '/tables/' + encodeURIComponent(text.slice(0, dot)) + '/values/' + encodeURIComponent(text.slice(dot + 1)));
      return values.map((value) => ({ text: value }));
    }

    async testDatasource() {
      const tables = await this.tables();
      return { status: 'success', message: 'Connected. You can read ' + tables.length + ' table(s).' };
    }
  }

  function QueryEditor(props) {
    const query = Object.assign(props.datasource.getDefaultQuery(), props.query);
    const [tables, setTables] = React.useState([]);
    const [columns, setColumns] = React.useState([]);
    const [error, setError] = React.useState('');
    const fail = (e) => setError(e.message);
    React.useEffect(() => { props.datasource.tables().then(setTables).catch(fail); }, [props.datasource]);
    React.useEffect(() => {
      setColumns([]);
      if (query.table) props.datasource.columns(runtime.getTemplateSrv().replace(query.table)).then((c) => { setColumns(c); setError(''); }).catch(fail);
    }, [props.datasource, query.table]);

    const change = (part, run) => { props.onChange(Object.assign({}, query, part)); if (run !== false) props.onRunQuery(); };
    const option = (name) => ({ label: name, value: name });
    const names = (list) => list.map((o) => o.value);
    const numeric = !query.aggregate || query.aggregate === 'count' ? columns.filter((c) => c.type !== 'time') : columns.filter((c) => c.type === 'number' || c.name.includes('.'));
    const texts = columns.filter((c) => c.type !== 'time' && c.type !== 'json');
    const field = (label, tooltip, child) => h(ui.InlineField, { label, tooltip, labelWidth: 16, grow: true }, child);
    const filters = query.filters || [];
    const setFilter = (i, part, run) => change({ filters: filters.map((f, n) => (n === i ? Object.assign({}, f, part) : f)) }, run);

    return h('div', null,
      error && h(ui.Alert, { title: error, severity: 'error' }),
      h(ui.InlineFieldRow, null,
        field('Table', undefined, h(ui.Select, { 'aria-label': 'Table', options: tables.map(option), value: query.table || null, allowCustomValue: true, onChange: (o) => change({ table: o.value, fields: [], labels: [], filters: [] }) })),
        field('Calculation', 'Per interval of the panel', h(ui.Select, { 'aria-label': 'Calculation', options: AGGREGATES, value: query.aggregate || '', onChange: (o) => change({ aggregate: o.value }) }))),
      h(ui.InlineFieldRow, null,
        field('Values', query.aggregate ? 'Numbers to calculate with' : 'Empty: all columns', h(ui.MultiSelect, { 'aria-label': 'Values', options: numeric.map((c) => option(c.name)), value: query.fields, onChange: (o) => change({ fields: names(o) }) })),
        field('Split by', 'One series for every value', h(ui.MultiSelect, { 'aria-label': 'Split by', options: texts.map((c) => option(c.name)), value: query.labels, onChange: (o) => change({ labels: names(o) }) }))),
      filters.map((filter, i) => h(ui.InlineFieldRow, { key: i },
        field('Only where', undefined, h(ui.Select, { 'aria-label': 'Filter field', options: texts.map((c) => option(c.name)), value: filter.field || null, onChange: (o) => setFilter(i, { field: o.value }) })),
        field('is', 'A value or a variable such as $room', h(ui.Input, { 'aria-label': 'Filter value', value: filter.value || '', onChange: (e) => setFilter(i, { value: e.currentTarget.value }, false), onBlur: props.onRunQuery })),
        h(ui.Button, { variant: 'secondary', icon: 'trash-alt', 'aria-label': 'Remove filter', onClick: () => change({ filters: filters.filter((_, n) => n !== i) }) }))),
      h(ui.Button, { variant: 'secondary', size: 'sm', icon: 'plus', onClick: () => change({ filters: filters.concat([{ field: '', value: '' }]) }, false) }, 'Filter'));
  }

  function ConfigEditor() {
    return h(ui.Alert, { title: 'Set up by the platform', severity: 'info' }, 'This data source is created for every tenant and shows each user the data they may read.');
  }

  return { plugin: new data.DataSourcePlugin(DataSource).setQueryEditor(QueryEditor).setConfigEditor(ConfigEditor) };
});
