import { LIMITATIONS } from '../data/limitations'

export function Limitations() {
  return (
    <>
      <header className="page-head">
        <h1 tabIndex={-1}>Known limitations</h1>
        <p>What to keep in mind when you read results in this console or run the backend.</p>
      </header>
      <section className="limitations">
        {LIMITATIONS.map(({ id, title, detail }) => (
          <article key={id}>
            <h2>{title}</h2>
            <p>{detail}</p>
          </article>
        ))}
      </section>
    </>
  )
}
