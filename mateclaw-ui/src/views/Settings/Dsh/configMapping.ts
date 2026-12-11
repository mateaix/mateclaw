export interface DshConfigForm {
  reasoning_effort: string
  session_mode: string
  profile: string
  patch_paths: string
  home_root: string
  executable_path: string
  cordis_config_path: string
  working_directory: string
  base_url: string
  model_name: string
  api_key: string
}

const MANAGED_KEYS = {
  reasoning_effort: 'dsh.reasoning_effort',
  session_mode: 'dsh.session_mode',
  profile: 'dsh.profile',
  patch_paths: 'dsh.patch_paths',
  home_root: 'dsh.home_root',
  executable_path: 'dsh.executable_path',
  cordis_config_path: 'dsh.cordis_config_path',
  working_directory: 'dsh.working_directory',
  base_url: 'dsh.base_url',
  model_name: 'dsh.model_name',
  api_key: 'dsh.api_key',
} as const satisfies Record<keyof DshConfigForm, string>

const FORM_FIELDS = Object.keys(MANAGED_KEYS) as Array<keyof DshConfigForm>

export function createEmptyDshConfigForm(): DshConfigForm {
  return {
    reasoning_effort: 'inherit',
    session_mode: 'fresh',
    profile: 'sdk',
    patch_paths: '[]',
    home_root: '',    executable_path: '',
    cordis_config_path: '',
    working_directory: '',
    base_url: '',
    model_name: '',
    api_key: '',
  }
}

export function managedConfigToForm(
  managed: Record<string, string | null | undefined>,
): DshConfigForm {
  const form = createEmptyDshConfigForm()
  for (const field of FORM_FIELDS) {
    form[field] = managed[MANAGED_KEYS[field]] ?? form[field]
  }
  if (!form.reasoning_effort) form.reasoning_effort = 'inherit'
  if (!form.session_mode) form.session_mode = 'fresh'
  if (form.api_key.startsWith('****')) form.api_key = ''
  return form
}

export function formToManagedConfig(form: DshConfigForm): Record<string, string> {
  if (!['inherit', 'off', 'low', 'medium', 'high', 'max'].includes(form.reasoning_effort)) throw new Error('请选择有效的推理档位')
  if (!['fresh', 'resume'].includes(form.session_mode)) throw new Error('请选择有效的会话模式')
  const patches: unknown = JSON.parse(form.patch_paths || '[]')
  if (!Array.isArray(patches) || patches.some(path => typeof path !== 'string' || !(/^(?:\/|[A-Za-z]:[\\/])/.test(path)))) {
    throw new Error('Patch 必须是绝对路径组成的 JSON 数组')
  }
  return Object.fromEntries(
    FORM_FIELDS.map(field => [MANAGED_KEYS[field], form[field]]),
  )
}
