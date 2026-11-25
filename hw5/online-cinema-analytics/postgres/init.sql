CREATE TABLE IF NOT EXISTS daily_metrics (
    id SERIAL PRIMARY KEY,
    metric_date DATE NOT NULL,
    metric_name VARCHAR(100) NOT NULL,
    dimension VARCHAR(100) NOT NULL DEFAULT 'ALL',
    metric_value DOUBLE PRECISION NOT NULL,
    calculated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_daily_metric UNIQUE (metric_date, metric_name, dimension)
);

CREATE INDEX idx_daily_metrics_date ON daily_metrics(metric_date);
