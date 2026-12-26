import { useId } from 'react'
import { fieldError, type Endpoint, type FormValues } from '../data/endpoints'
import { useConsole } from '../store'

interface Props {
  endpoint: Endpoint
  values: FormValues
  onChange: (values: FormValues) => void
  /** Show errors for empty fields too, after a send attempt. */
  showAll: boolean
  disabled?: boolean
}

export function Fields({ endpoint, values, onChange, showAll, disabled }: Props) {
  const prefix = useId()
  const { knownIds } = useConsole()
  return (
    <>
      {endpoint.fields.map((field) => {
        const id = `${prefix}-${field.name}`
        const value = values[field.name] ?? ''
        const error = showAll || value ? fieldError(field, value) : null
        const warning = !error && value ? field.warn?.(value) : null
        const suggestions = field.suggest ? knownIds[field.suggest] : []
        const describedBy = [field.hint && `${id}-hint`, error && `${id}-error`, warning && `${id}-warn`].filter(Boolean).join(' ')
        const common = {
          id, value, disabled, required: field.required,
          'aria-invalid': error ? true : undefined,
          'aria-describedby': describedBy || undefined,
        }
        const update = (next: string) => onChange({ ...values, [field.name]: next })
        return (
          <div className="field" key={field.name}>
            <label htmlFor={id}>{field.label}{!field.required && <span className="muted"> (optional)</span>}</label>
            <span className="field-where">{field.in}: {field.name}</span>
            {field.options ? (
              <select {...common} onChange={(event) => update(event.target.value)}>
                {field.options.map((option) => <option key={option}>{option}</option>)}
              </select>
            ) : (
              <input
                {...common}
                type="text"
                inputMode={field.kind === 'amount' ? 'decimal' : field.kind === 'email' ? 'email' : undefined}
                autoComplete="off"
                spellCheck={false}
                list={suggestions.length ? `${id}-list` : undefined}
                onChange={(event) => update(event.target.value)}
              />
            )}
            {suggestions.length > 0 && <datalist id={`${id}-list`}>{suggestions.map((item) => <option key={item} value={item} />)}</datalist>}
            {field.hint && <p className="hint" id={`${id}-hint`}>{field.hint}</p>}
            {error && <p className="field-error" id={`${id}-error`}>Error: {error}</p>}
            {warning && <p className="field-warning" id={`${id}-warn`}>Note: {warning}</p>}
          </div>
        )
      })}
    </>
  )
}
