use super::*;
use std::{path::Path, sync::atomic::AtomicUsize};

#[derive(Clone)]
pub struct Sample {
    address: String,
    budget: Arc<Mutex<Option<Arc<AtomicUsize>>>>,
}

impl PartialEq for Sample {
    fn eq(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.budget, &other.budget)
    }
}

pub struct Guard<'a>(&'a Sample);
impl Guard<'_> {
    pub fn path(&self) -> &Path {
        Path::new(&self.0.address)
    }
}
impl Drop for Guard<'_> {
    fn drop(&mut self) {
        if let Ok(mut active) = self.0.budget.lock()
            && let Some(bytes) = active.take()
        {
            bytes.store(0, Ordering::Relaxed);
        }
    }
}

impl Relay {
    pub fn preview_stream(&self) -> Option<Guard<'_>> {
        self.sample.reserve(12 * 1024 * 1024)
    }

    pub fn sample(&self) -> Sample {
        self.sample.clone()
    }
}

impl Sample {
    pub(super) fn new(address: &str) -> Self {
        Self {
            address: format!("{address}/sample"),
            budget: Arc::default(),
        }
    }
    pub(crate) fn start(&self) -> Option<Guard<'_>> {
        self.reserve(128 * 1024 * 1024)
    }
    fn reserve(&self, limit: usize) -> Option<Guard<'_>> {
        let mut active = self.budget.lock().ok()?;
        if active.is_some() {
            return None;
        }
        *active = Some(Arc::new(AtomicUsize::new(limit)));
        Some(Guard(self))
    }
    pub(super) async fn forward(
        &self,
        source: State<Upstream>,
        method: Method,
        headers: HeaderMap,
    ) -> std::result::Result<Response, StatusCode> {
        let budget = self
            .budget
            .lock()
            .ok()
            .and_then(|value| value.clone())
            .filter(|value| value.load(Ordering::Relaxed) > 0)
            .ok_or(StatusCode::NOT_FOUND)?;
        let State(mut source) = source;
        source.revision = None;
        source.opening = Arc::default();
        source.timing = Arc::default();
        let mut headers = headers;
        if !headers.contains_key(header::RANGE) {
            headers.insert(header::RANGE, HeaderValue::from_static("bytes=0-"));
        }
        let response = forward(State(source), method, headers).await?;
        if response.status() != StatusCode::PARTIAL_CONTENT {
            return Err(StatusCode::RANGE_NOT_SATISFIABLE);
        }
        let (parts, body) = response.into_parts();
        let data = body.into_data_stream().take_while(move |entry| {
            let allowed = entry.as_ref().is_ok_and(|bytes| {
                budget
                    .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |left| {
                        left.checked_sub(bytes.len())
                    })
                    .is_ok()
            });
            if !allowed {
                budget.store(0, Ordering::Relaxed);
            }
            std::future::ready(allowed)
        });
        Ok(Response::from_parts(parts, Body::from_stream(data)))
    }
}

#[tokio::test]
async fn sampling_requires_lease_and_range() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/film", listener.local_addr().unwrap());
    let router = Router::new().route(
        "/film",
        get(|| async {
            Response::builder()
                .status(206)
                .header(header::CONTENT_RANGE, "bytes 0-3/4")
                .body(Body::from("film"))
                .unwrap()
        }),
    );
    let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let http = crate::sources::client().unwrap();
    let relay = Relay::start(http.get(url)).await.unwrap();
    let sample = relay.sample();
    let fetch = || {
        http.get(&sample.address)
            .header(header::RANGE, "bytes=0-")
            .send()
    };
    assert_eq!(fetch().await.unwrap().status(), 404);
    let guard = sample.start().unwrap();
    assert!(sample.start().is_none());
    assert_eq!(fetch().await.unwrap().text().await.unwrap(), "film");
    drop(guard);
    assert_eq!(fetch().await.unwrap().status(), 404);
    let quota = sample.reserve(4).unwrap();
    assert_eq!(fetch().await.unwrap().text().await.unwrap(), "film");
    assert_eq!(fetch().await.unwrap().status(), 404);
    drop(quota);
    assert!(relay.preview_stream().is_some());
    service.abort();
}
