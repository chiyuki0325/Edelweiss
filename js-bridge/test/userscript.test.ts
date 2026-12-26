import assert from 'node:assert/strict';
import { test } from 'node:test';
import { userScriptModule } from '../src/userscript-module.js';

test('软反馈识别不同话题中重复的反转，跳过引用和之后的正常发言', async t => {
  const module = userScriptModule();
  t.after(() => module.close?.());
  const assess = (...texts: string[]) => module.dispatch('assess', {
    scripts: ['rhetorical-contrast'], messages: texts.map(text => ({ text, hasAssignedWork: false })),
  });
  const first = '哪里是笔误，分明是留的密码本';
  const second = '这哪是人偶，这是男大标准出厂皮肤';
  assert.deepEqual(await assess(first), []);
  assert.deepEqual(await assess(first, '「这哪是，简直是」也是评论句式'), []);
  assert.notDeepEqual(await assess(first, second), []);
  assert.deepEqual(await assess(first, second, '这件衣服还有蓝色的'), []);
});

test('附和提醒区分短附和、句中确认与受托回答', async t => {
  const module = userScriptModule();
  t.after(() => module.close?.());
  const assess = (text: string, hasAssignedWork = false) => module.dispatch('assess', {
    scripts: ['agreement'], messages: [{ text: '确实挺难的' }, { text, hasAssignedWork }],
  });
  const hits = await assess('那确实难受');
  assert.ok(Array.isArray(hits) && hits.length === 1 && hits[0].script === 'agreement' && hits[0].feedback);
  assert.deepEqual(await assess('编译出的汇编里确实只有循环'), []);
  assert.deepEqual(await assess('确实有这个配置', true), []);
});

test('防御性写作按发言累计不同句式，单次叠加限定、引用和正常收尾不触发', async t => {
  const module = userScriptModule();
  t.after(() => module.close?.());
  const first = '但这只能说明经过了使用公网地址的路由器，不能单凭它认定流量经过了公共互联网。';
  const second = '可能是私网路由被通告，也可能是走了默认路由；单凭追踪还分不清。';
  const assess = (...texts: string[]) => module.dispatch('assess', {
    scripts: ['defensive-writing'], messages: texts.map(text => ({ text })),
  });
  assert.deepEqual(await assess(first), []);
  assert.notDeepEqual(await assess('部分节点无回复；还不能据此判断透明代理怎么处理的。', first), []);
  assert.notDeepEqual(await assess(first, second), []);
  assert.deepEqual(await assess(first, '「但这不代表」就是典型的东坡语法。'), []);
  assert.deepEqual(await assess(first, '仅凭日志无法判断。查完代码，确认是配置写错了。'), []);
  assert.deepEqual(await assess(first, second, '已经修好了。'), []);
});
