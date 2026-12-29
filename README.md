# gru-module-elasticdata-appointment
Module for statistics on appointments

## Update of the index after an outage

Each change of an appointment, of a slot or of a form is recorded in the queue of the indexing before the call to Elasticsearch, and removed from it once Elasticsearch has taken it. While Elasticsearch does not answer, the events only fill the queue: they do not wait for Elasticsearch.

The daemon `appointmentIndexReplay` does the pending updates as soon as Elasticsearch answers again, and at each of its runs. A change made before this version, or lost for another reason, needs a full indexing. A document whose content Elasticsearch refuses (status 400) is not tried again: a WARN of plugin-elasticdata counts them, and gives their ids at the DEBUG level.

The pending updates are shown in the back office screen of plugin-elasticdata under the data source `elasticdata-appointment.pending`. Do not remove them there: the changes would be missing in the indexes.

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `daemon.appointmentIndexReplay.interval` | Seconds between two runs of the daemon| 300|
|  `daemon.appointmentIndexReplay.onstartup` | Start the daemon with the site (1) or not (0)| 1|

On a site with several instances, the daemon may run on each of them: an update reads the current data of the appointment again, so doing it twice gives the same index.
