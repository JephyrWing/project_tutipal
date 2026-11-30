const { randomUUID } = require('node:crypto')

// In-memory identity for one prepared selection. No window title is persisted.
function createHelpShareTray({ isTarget, stopCapture, onChange }) {
  let current = null
  const notify = () => onChange()
  return {
    prepare(owner, target) {
      if (!owner || typeof target?.id !== 'string' || target.id.length > 200
          || !/^(window|screen):/.test(target.id) || typeof target.name !== 'string' || !target.name.trim()) return null
      const ticket = randomUUID()
      current = { owner, id: target.id, name: target.name.replace(/[\x00-\x1f\x7f]/g, ' ').slice(0, 120), ticket, active: false }
      notify()
      return ticket
    },
    update(owner, ticket, active) {
      if (!current || owner !== current.owner || ticket !== current.ticket || typeof active !== 'boolean') return false
      if (active && !isTarget(owner, current.id)) return false
      if (active) current.active = true
      else current = null
      notify()
      return true
    },
    stop(owner) {
      if (!current || (owner && current.owner !== owner)) return false
      const previous = current
      current = null
      notify()
      stopCapture(previous.owner, previous.ticket)
      return true
    },
    state() { return current?.active ? { active: true, name: current.name } : { active: false, name: '' } },
  }
}
module.exports = { createHelpShareTray }
