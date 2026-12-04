import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react'
import { Icon } from './Icon'
import { Spinner } from './Spinner'
import type { ControlSize } from './Input'

export interface VerticalBounds {
  top: number
  bottom: number
}

export interface SelectLayout {
  placement: 'top' | 'bottom'
  /** Present only when the chosen side cannot fit the whole list; caps the list so it stays inside the clip area. */
  maxHeight?: number
}

/** Smallest list height we shrink to (about one option plus list padding), so the list never collapses entirely. */
const MIN_LIST_HEIGHT = 44

/** Vertical area that can show the list: the nearest clipping ancestor (or dialog) intersected with the viewport. */
function getClipBounds(node: HTMLElement): VerticalBounds {
  let current: HTMLElement | null = node.parentElement
  let rect: VerticalBounds = { top: 0, bottom: window.innerHeight }
  while (current) {
    const style = getComputedStyle(current)
    const overflowY = style.overflowY
    const clips = overflowY === 'auto' || overflowY === 'scroll' || overflowY === 'hidden'
    if (clips || current.getAttribute('role') === 'dialog' || current.classList.contains('cwgsyw-dialog')) {
      rect = current.getBoundingClientRect()
      break
    }
    current = current.parentElement
  }
  return { top: Math.max(rect.top, 0), bottom: Math.min(rect.bottom, window.innerHeight) }
}

/**
 * Opens below when the whole list fits there; otherwise opens on the roomier side (same rule as before).
 * When that side is still too short, the list height is capped to the room available, so the first options are
 * scrollable instead of being clipped by the container (an upward list used to lose its first option).
 */
export function resolveSelectLayout(trigger: VerticalBounds, clip: VerticalBounds, listHeight: number, gap = 4): SelectLayout {
  const spaceBelow = clip.bottom - trigger.bottom - gap
  const spaceAbove = trigger.top - clip.top - gap
  if (spaceBelow >= listHeight) return { placement: 'bottom' }
  const placement = spaceAbove > spaceBelow ? 'top' : 'bottom'
  const room = Math.floor(placement === 'top' ? spaceAbove : spaceBelow)
  if (room >= listHeight) return { placement }
  return { placement, maxHeight: Math.max(room, MIN_LIST_HEIGHT) }
}


export interface SelectOption {
  value: string
  label: string
  disabled?: boolean
}

export interface SelectProps {
  id?: string
  className?: string
  size?: ControlSize
  error?: boolean
  disabled?: boolean
  loading?: boolean
  overlay?: boolean
  open?: boolean
  defaultOpen?: boolean
  placeholder?: string
  value?: string
  options?: SelectOption[]
  'aria-describedby'?: string
  'aria-label'?: string
  'aria-invalid'?: boolean | 'true' | 'false'
  'aria-required'?: boolean | 'true' | 'false'
  onChange?: (value: string) => void
  onOpenChange?: (open: boolean) => void
}

export function Select({
  id,
  className,
  size = 'md',
  error = false,
  disabled = false,
  loading = false,
  overlay = false,
  open,
  defaultOpen = false,
  placeholder = '请选择',
  value,
  options = [],
  onChange,
  onOpenChange,
  ...aria
}: SelectProps) {
  const listId = useId()
  const rootRef = useRef<HTMLDivElement>(null)
  const listRef = useRef<HTMLUListElement>(null)
  const [uncontrolledOpen, setUncontrolledOpen] = useState(defaultOpen)
  const [layout, setLayout] = useState<SelectLayout>({ placement: 'bottom' })
  const placement = layout.placement
  const isOpen = open ?? uncontrolledOpen
  const selected = options.find((option) => option.value === value)
  const setOpen = useCallback((next: boolean) => {
    if (next && overlay && rootRef.current) {
      const estimated = Math.min(Math.max(options.length, 1), 5) * 36 + 8
      setLayout(resolveSelectLayout(rootRef.current.getBoundingClientRect(), getClipBounds(rootRef.current), estimated))
    } else if (!next) {
      setLayout({ placement: 'bottom' })
    }
    if (open == null) setUncontrolledOpen(next)
    onOpenChange?.(next)
  }, [onOpenChange, open, options.length, overlay])

  useEffect(() => {
    if (!isOpen) return

    const closeOnOutsidePointer = (event: PointerEvent) => {
      if (!rootRef.current?.contains(event.target as Node)) setOpen(false)
    }

    document.addEventListener('pointerdown', closeOnOutsidePointer)
    return () => document.removeEventListener('pointerdown', closeOnOutsidePointer)
  }, [isOpen, setOpen])

  useLayoutEffect(() => {
    if (!isOpen || !overlay || !rootRef.current || !listRef.current) return
    // Measure the list at its natural (CSS-capped) height, not at a cap applied by a previous layout.
    const list = listRef.current
    const appliedMaxHeight = list.style.maxHeight
    list.style.maxHeight = ''
    const naturalHeight = list.getBoundingClientRect().height
    list.style.maxHeight = appliedMaxHeight
    setLayout(resolveSelectLayout(rootRef.current.getBoundingClientRect(), getClipBounds(rootRef.current), naturalHeight))
  }, [isOpen, options.length, overlay])

  function onKeyDown(event: KeyboardEvent<HTMLButtonElement>) {
    if (event.key === 'Escape') setOpen(false)
    if (event.key === 'ArrowDown' || event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      setOpen(true)
    }
  }

  return (
    <div ref={rootRef} className={[overlay ? 'cwgsyw-select' : '', className].filter(Boolean).join(' ') || undefined}>
      <button
        {...aria}
        id={id}
        type="button"
        className={['cwgsyw-control', `cwgsyw-control--${size}`, error ? 'cwgsyw-control--error' : ''].filter(Boolean).join(' ')}
        disabled={disabled || loading}
        aria-haspopup="listbox"
        aria-expanded={isOpen}
        aria-controls={listId}
        onClick={() => setOpen(!isOpen)}
        onKeyDown={onKeyDown}
      >
        <span style={{ flex: 1, textAlign: 'left', color: selected ? undefined : 'var(--cwgsyw-text-tertiary)' }}>
          {selected?.label ?? placeholder}
        </span>
        {loading ? <Spinner size="sm" showLabel={false} /> : <Icon name="chevron-down" size="sm" />}
      </button>
      {isOpen ? (
        <ul
          ref={listRef}
          id={listId}
          className={`cwgsyw-listbox${overlay ? ' cwgsyw-listbox--overlay' : ''}`}
          data-placement={overlay ? placement : undefined}
          style={overlay && layout.maxHeight != null ? { maxHeight: layout.maxHeight } : undefined}
          role="listbox"
        >
          {options.map((option) => (
            <li key={option.value}>
              <button
                type="button"
                role="option"
                aria-selected={option.value === value}
                disabled={option.disabled}
                onClick={() => {
                  onChange?.(option.value)
                  setOpen(false)
                }}
              >
                {option.label}
              </button>
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  )
}

export function Combobox({
  id,
  size = 'md',
  error = false,
  disabled = false,
  loading = false,
  placeholder = '搜索并选择',
  value,
  options = [],
  onChange,
  ...aria
}: SelectProps) {
  const listId = useId()
  const [query, setQuery] = useState(value ?? '')
  const [isOpen, setOpen] = useState(false)
  const filtered = useMemo(
    () => options.filter((option) => option.label.toLowerCase().includes(query.toLowerCase())),
    [options, query],
  )

  return (
    <div>
      <div className={['cwgsyw-control', `cwgsyw-control--${size}`, error ? 'cwgsyw-control--error' : ''].filter(Boolean).join(' ')}>
        <input
          {...aria}
          id={id}
          disabled={disabled || loading}
          placeholder={placeholder}
          value={query}
          role="combobox"
          aria-expanded={isOpen}
          aria-controls={listId}
          autoComplete="off"
          onChange={(event) => {
            setQuery(event.target.value)
            setOpen(true)
          }}
          onFocus={() => setOpen(true)}
          onKeyDown={(event) => {
            if (event.key === 'Escape') setOpen(false)
          }}
        />
        <Icon name="chevron-down" size="sm" />
      </div>
      {isOpen ? (
        <ul id={listId} className="cwgsyw-listbox" role="listbox">
          {filtered.map((option) => (
            <li key={option.value}>
              <button
                type="button"
                role="option"
                aria-selected={option.value === value}
                onClick={() => {
                  setQuery(option.label)
                  onChange?.(option.value)
                  setOpen(false)
                }}
              >
                {option.label}
              </button>
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  )
}
