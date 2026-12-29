import { Component } from 'react'
import type { MouseEvent, ReactNode } from 'react'
import { Button } from '@liberation-data/desk/react'

interface Props {
  /** What is said in its place, a sentence: "Mail can’t show this message." */
  readonly failed: string
  /** How that is drawn, where words and Try again don't fit: a row of the list. */
  readonly instead?: (failed: string) => ReactNode
  /**
   * What is drawn: once any of these is another, a failure is over, and it is tried afresh. Each the same from draw to
   * draw until then: one made anew would have it fail again, and say so again, at each.
   */
  readonly of: readonly unknown[]
  readonly children: ReactNode
}

/**
 * A part of Mail's window that costs only itself when it throws as it is drawn (#582): words and Try again in its place,
 * the rest of the window going on. Without one the error reaches Desk's own boundary, which gives up the whole window.
 */
export class Drawn extends Component<Props, { readonly error: boolean; readonly of: readonly unknown[] }> {
  override state = { error: false, of: this.props.of }

  static getDerivedStateFromError() {
    return { error: true }
  }

  static getDerivedStateFromProps(props: Props, state: { readonly of: readonly unknown[] }) {
    return props.of.length === state.of.length && props.of.every((x, i) => x === state.of[i]) ? null : { error: false, of: props.of }
  }

  override componentDidCatch(error: unknown) {
    // Still reported, as Desk does: it is a bug.
    console.error(this.props.failed, error)
  }

  private readonly again = (e: MouseEvent<HTMLElement>) => {
    // As Desk's Reload: the button goes, so the keyboard is left on the window, not dropped on the page.
    e.currentTarget.closest<HTMLElement>('[data-desk-window]')?.focus()
    this.setState({ error: false })
  }

  override render() {
    if (!this.state.error) return this.props.children
    if (this.props.instead) return this.props.instead(this.props.failed)
    return (
      <div className="not-drawn" role="alert">
        <span>{this.props.failed}</span>
        <Button size="small" onClick={this.again}>Try again</Button>
      </div>
    )
  }
}
