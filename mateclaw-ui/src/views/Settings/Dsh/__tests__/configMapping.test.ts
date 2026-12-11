import { describe, expect, it } from 'vitest'
import {
  createEmptyDshConfigForm,
  formToManagedConfig,
  managedConfigToForm,
} from '../configMapping'

describe('DSH managed configuration mapping', () => {
  it('maps canonical managed keys into the settings form', () => {
    expect(managedConfigToForm({
      'dsh.executable_path': '/opt/dsh/bin',
      'dsh.cordis_config_path': '/opt/dsh/cordis.yml',
      'dsh.working_directory': '/srv/workspace',
      'dsh.base_url': 'https://api.deepseek.com',
      'dsh.model_name': 'deepseek-chat',
      'dsh.api_key': 'plain-test-key',
    })).toEqual({
      reasoning_effort: 'inherit',
      session_mode: 'fresh',
      profile: 'sdk',
      patch_paths: '[]',
      home_root: '',
      executable_path: '/opt/dsh/bin',
      cordis_config_path: '/opt/dsh/cordis.yml',
      working_directory: '/srv/workspace',
      base_url: 'https://api.deepseek.com',
      model_name: 'deepseek-chat',
      api_key: 'plain-test-key',
    })
  })

  it('uses empty form values for missing managed keys and masked secrets', () => {
    expect(managedConfigToForm({ 'dsh.api_key': '****abcd' }))
      .toEqual(createEmptyDshConfigForm())
  })

  it('maps every settings form field to the canonical backend key', () => {
    const payload = formToManagedConfig({
      reasoning_effort: 'inherit',
      session_mode: 'fresh',
      profile: 'sdk',
      patch_paths: '["/tmp/my patch.yml"]',
      home_root: '/tmp/dsh-home',
      executable_path: '/opt/dsh/bin',
      cordis_config_path: '/opt/dsh/cordis.yml',
      working_directory: '/srv/workspace',
      base_url: 'https://api.deepseek.com',
      model_name: 'deepseek-chat',
      api_key: '',
    })

    expect(payload).toEqual({
      'dsh.reasoning_effort': 'inherit',
      'dsh.session_mode': 'fresh',
      'dsh.profile': 'sdk',
      'dsh.patch_paths': '["/tmp/my patch.yml"]',
      'dsh.home_root': '/tmp/dsh-home',
      'dsh.executable_path': '/opt/dsh/bin',
      'dsh.cordis_config_path': '/opt/dsh/cordis.yml',
      'dsh.working_directory': '/srv/workspace',
      'dsh.base_url': 'https://api.deepseek.com',
      'dsh.model_name': 'deepseek-chat',
      'dsh.api_key': '',
    })
    expect(payload).not.toHaveProperty('executable_path')
  })
})

it('rejects patch lists that are not JSON arrays of absolute paths', () => {
  const form = createEmptyDshConfigForm()
  form.patch_paths = '["relative.yml"]'
  expect(() => formToManagedConfig(form)).toThrow()
  form.patch_paths = '{}'
  expect(() => formToManagedConfig(form)).toThrow()
})


it('persists runtime continuity settings and retains safe legacy defaults', () => {
  const form = createEmptyDshConfigForm()
  expect(form.session_mode).toBe('fresh')
  expect(form.reasoning_effort).toBe('inherit')
  const restored = managedConfigToForm({ 'dsh.session_mode': 'resume', 'dsh.reasoning_effort': 'high' })
  expect(formToManagedConfig(restored)).toMatchObject({ 'dsh.session_mode': 'resume', 'dsh.reasoning_effort': 'high' })
})


it('uses safe defaults for empty fields returned by an older managed configuration', () => {
  expect(managedConfigToForm({ 'dsh.session_mode': '', 'dsh.reasoning_effort': '' }))
    .toMatchObject({ session_mode: 'fresh', reasoning_effort: 'inherit' })
})
