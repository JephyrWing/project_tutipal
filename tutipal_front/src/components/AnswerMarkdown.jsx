import Markdown from 'react-markdown'
import './AnswerMarkdown.css'

const ELEMENTS = ['p', 'strong', 'em', 'ul', 'ol', 'li', 'pre', 'code', 'blockquote', 'a', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'br']

function webLink(value) {
  try {
    const url = new URL(value)
    return ['https:', 'http:'].includes(url.protocol) ? url.href : undefined
  } catch {
    return undefined
  }
}

const components = {
  a: ({ href, children }) => href
    ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a>
    : <span>{children}</span>,
}

/** Model output is text/Markdown data: never interpret HTML or load images. */
export default function AnswerMarkdown({ children }) {
  return <div className="answer-markdown">
    <Markdown skipHtml allowedElements={ELEMENTS} urlTransform={webLink} components={components}>{children}</Markdown>
  </div>
}
