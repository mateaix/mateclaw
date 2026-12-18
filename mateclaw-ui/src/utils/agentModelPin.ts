type Model = { provider: string; modelName: string }

export function agentModelPin(model: Model): string {
  return `@${model.provider}/${model.modelName}`
}

export function findAgentModel<T extends Model>(models: readonly T[], value: string) {
  return /^@[^/]+\//.test(value)
    ? models.find(model => agentModelPin(model) === value)
    : models.find(model => model.modelName === value)
}
