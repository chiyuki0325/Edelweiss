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
  assert.notDeepEqual(await assess('那确实难受'), []);
  assert.deepEqual(await assess('编译出的汇编里确实只有循环'), []);
  assert.deepEqual(await assess('确实有这个配置', true), []);
});
