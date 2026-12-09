CREATE TABLE public.customers (
    id SERIAL PRIMARY KEY,
    name VARCHAR(100),
    email VARCHAR(100)
);
INSERT INTO public.customers (name, email) VALUES ('John Doe', 'john@example.com');
INSERT INTO public.customers (name, email) VALUES ('Albert Ross', 'albert@example.com');
INSERT INTO public.customers (name, email) VALUES ('Jack Miel', 'jack@example.com');
INSERT INTO public.customers (name, email) VALUES ('Rose Cook', 'rose@example.com');
INSERT INTO public.customers (name, email) VALUES ('Michael Schum', 'michael@example.com');
INSERT INTO public.customers (name, email) VALUES ('Mira Oile', 'mira@example.com');
CREATE TABLE public.customers_filtered (
    id SERIAL PRIMARY KEY,
    name VARCHAR(100),
    email VARCHAR(100)
);